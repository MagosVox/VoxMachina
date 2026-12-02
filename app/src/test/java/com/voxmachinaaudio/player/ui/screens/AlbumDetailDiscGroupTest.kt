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

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [groupTracksByDisc] / [hasMultipleDiscs] — the pure grouping core of the
 * album-detail per-disc subheader rendering (Rite of the Sundered Pressing — Gate 5,
 * Numbered Disc). No Compose runtime; the LazyColumn interleaving that consumes these is
 * the Compose-harness-blocked boundary (same as Gate 4 re-anchor rendering).
 *
 * Verifies the two governing rules:
 *  - subheaders render ONLY when the album spans >1 distinct disc;
 *  - `null` discNumber → disc 1 (all-null → single disc → no header).
 * Plus the mixed-null case and the key-uniqueness precondition (header key ⊥ track-id key).
 */
class AlbumDetailDiscGroupTest {

    private fun song(id: Long, disc: Int?): Song = Song(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://track/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        discNumber = disc,
    )

    // ── Rule: null discNumber → disc 1 ────────────────────────────────────────

    /** A single disc-1 album → one group; no lone "DISC 1" header. */
    @Test
    fun `single explicit disc yields one group and suppresses header`() {
        val tracks = listOf(song(1, 1), song(2, 1), song(3, 1))
        val groups = groupTracksByDisc(tracks)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(listOf(1L, 2L, 3L), groups[0].tracks.map { it.id })
        assertFalse("single disc must not render a lone DISC 1 header", hasMultipleDiscs(groups))
    }

    /** All-null discNumber → collapses to disc 1 → single group → no header. */
    @Test
    fun `all-null discs collapse to single disc-1 group with no header`() {
        val tracks = listOf(song(10, null), song(11, null), song(12, null))
        val groups = groupTracksByDisc(tracks)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(listOf(10L, 11L, 12L), groups[0].tracks.map { it.id })
        assertFalse(hasMultipleDiscs(groups))
    }

    // ── Rule: subheaders only when >1 distinct disc ───────────────────────────

    /** Disc 1 + disc 2 → exactly two groups → headers shown; correct grouping. */
    @Test
    fun `two discs yield two groups and show headers`() {
        val tracks = listOf(
            song(1, 1), song(2, 1),
            song(3, 2), song(4, 2), song(5, 2),
        )
        val groups = groupTracksByDisc(tracks)
        assertEquals(2, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(2, groups[1].discNumber)
        assertEquals(listOf(1L, 2L), groups[0].tracks.map { it.id })
        assertEquals(listOf(3L, 4L, 5L), groups[1].tracks.map { it.id })
        assertTrue("two discs must render subheaders", hasMultipleDiscs(groups))
    }

    /** Three discs → three groups → three headers. */
    @Test
    fun `three discs yield three groups`() {
        val tracks = listOf(song(1, 1), song(2, 2), song(3, 3))
        val groups = groupTracksByDisc(tracks)
        assertEquals(3, groups.size)
        assertEquals(listOf(1, 2, 3), groups.map { it.discNumber })
        assertTrue(hasMultipleDiscs(groups))
    }

    // ── Mixed null + explicit disc ────────────────────────────────────────────

    /**
     * Mixed null + disc-2: the null-disc tracks group under disc 1, disc 2 gets its own
     * group — 2 discs → headers shown. (Upstream sort places `discNumber ?: 1` first, so
     * null-disc rows precede the disc-2 run.)
     */
    @Test
    fun `mixed null and disc-2 groups nulls under disc 1 and shows headers`() {
        val tracks = listOf(
            song(1, null), song(2, null), // → disc 1
            song(3, 2), song(4, 2),       // → disc 2
        )
        val groups = groupTracksByDisc(tracks)
        assertEquals(2, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(2, groups[1].discNumber)
        assertEquals(listOf(1L, 2L), groups[0].tracks.map { it.id })
        assertEquals(listOf(3L, 4L), groups[1].tracks.map { it.id })
        assertTrue(hasMultipleDiscs(groups))
    }

    /** Explicit disc-1 + null-disc interleaved-then-sorted: both fold into disc 1. */
    @Test
    fun `explicit disc-1 followed by null-disc stays one disc-1 group`() {
        val tracks = listOf(song(1, 1), song(2, null), song(3, 1))
        val groups = groupTracksByDisc(tracks)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(listOf(1L, 2L, 3L), groups[0].tracks.map { it.id })
        assertFalse(hasMultipleDiscs(groups))
    }

    // ── Edge cases ────────────────────────────────────────────────────────────

    /** Empty track list → empty groups → no headers. */
    @Test
    fun `empty tracks yield empty groups`() {
        val groups = groupTracksByDisc(emptyList())
        assertTrue(groups.isEmpty())
        assertFalse(hasMultipleDiscs(groups))
    }

    /** Single track (disc 2) → one group at disc 2 → no header (single distinct disc). */
    @Test
    fun `single track on disc 2 is one group with no header`() {
        val groups = groupTracksByDisc(listOf(song(1, 2)))
        assertEquals(1, groups.size)
        assertEquals(2, groups[0].discNumber)
        assertFalse(hasMultipleDiscs(groups))
    }

    /** Total-track invariant: grouping neither drops nor duplicates any track. */
    @Test
    fun `grouping preserves all tracks exactly once`() {
        val tracks = listOf(
            song(1, 1), song(2, 1),
            song(3, 2),
            song(4, 3), song(5, 3),
        )
        val groups = groupTracksByDisc(tracks)
        val flattened = groups.flatMap { it.tracks }.map { it.id }
        assertEquals(tracks.map { it.id }, flattened)
    }

    // ── Rite of the Reunified Annal — P2: DISCNUMBER=0 / negative → disc 1 ─────
    // `DISCNUMBER=0` is a real "unknown" tagger convention (admitted by
    // VorbisCommentDecoder). It must fold into disc 1, never fabricate "DISC 0".

    /** All disc-0 → single disc-1 group, no header (no phantom "DISC 0"). */
    @Test
    fun `all disc-0 collapses to single disc-1 group with no header`() {
        val tracks = listOf(song(1, 0), song(2, 0), song(3, 0))
        val groups = groupTracksByDisc(tracks)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(listOf(1L, 2L, 3L), groups[0].tracks.map { it.id })
        assertFalse("all-disc-0 must not render a phantom DISC 0 header", hasMultipleDiscs(groups))
    }

    /** Mixed disc-0 + disc-1 → ONE group (disc 1), no phantom "DISC 0"/"DISC 1" split. */
    @Test
    fun `mixed disc-0 and disc-1 fold into one disc-1 group no phantom DISC 0`() {
        val tracks = listOf(song(1, 0), song(2, 1), song(3, 0), song(4, 1))
        val groups = groupTracksByDisc(tracks)
        assertEquals("disc-0 and disc-1 are the same physical disc — one group", 1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(listOf(1L, 2L, 3L, 4L), groups[0].tracks.map { it.id })
        assertFalse(
            "a mixed 0/1 album must NOT fabricate DISC 0 / DISC 1 headers on a single disc",
            hasMultipleDiscs(groups),
        )
    }

    /** Mixed disc-0 + null → ONE group (disc 1); both "unknown" conventions coincide. */
    @Test
    fun `mixed disc-0 and null fold into one disc-1 group`() {
        val tracks = listOf(song(1, 0), song(2, null), song(3, 0))
        val groups = groupTracksByDisc(tracks)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertFalse(hasMultipleDiscs(groups))
    }

    /** disc-0 + disc-2 → TWO groups (disc 1 and disc 2), correct — 0 folds to 1. */
    @Test
    fun `disc-0 and disc-2 yield disc-1 and disc-2 groups`() {
        val tracks = listOf(song(1, 0), song(2, 0), song(3, 2), song(4, 2))
        val groups = groupTracksByDisc(tracks)
        assertEquals(2, groups.size)
        assertEquals(1, groups[0].discNumber)   // disc-0 folded to disc 1
        assertEquals(2, groups[1].discNumber)
        assertEquals(listOf(1L, 2L), groups[0].tracks.map { it.id })
        assertEquals(listOf(3L, 4L), groups[1].tracks.map { it.id })
        assertTrue("a genuine second disc still renders headers", hasMultipleDiscs(groups))
    }

    /** Negative discNumber → disc 1 (defensive: never a "DISC -1" header). */
    @Test
    fun `negative discNumber folds to disc 1`() {
        val tracks = listOf(song(1, -1), song(2, -5), song(3, 1))
        val groups = groupTracksByDisc(tracks)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].discNumber)
        assertEquals(listOf(1L, 2L, 3L), groups[0].tracks.map { it.id })
        assertFalse(hasMultipleDiscs(groups))
    }

    // ── Order-independence (root-cause: group by distinct disc, not runs) ──────

    /**
     * UNSORTED input interleaving disc 1 and disc 2 — `[disc1-A, disc2-B, disc1-C]`.
     * The order-independent grouping must still yield exactly 2 groups (disc 1 = [A, C],
     * disc 2 = [B]), ascending, with within-disc encounter order preserved. Critically,
     * the derived disc-header keys stay unique — a duplicate header key is structurally
     * impossible because each distinct disc maps to exactly one group.
     *
     * Witnesses BOTH key regimes (Rite of the Cloven Shelf — Gate 2, Juris P1: this test
     * previously re-derived the legacy `"disc_header_$n"` literal only, which would stay
     * green across a namespacing rename and falsely witness a stale format). Both regimes
     * are exercised via [RenderSection.discHeaderKey] — the actual key-minting function the
     * composable calls — not a re-derived string literal.
     */
    @Test
    fun `unsorted interleaved discs yield one ascending group per disc with unique keys`() {
        // A = id 1 (disc 1), B = id 2 (disc 2), C = id 3 (disc 1) — deliberately unsorted.
        val tracks = listOf(song(1, 1), song(2, 2), song(3, 1))
        val groups = groupTracksByDisc(tracks)

        // Exactly one group per distinct disc, ascending.
        assertEquals(2, groups.size)
        assertEquals(listOf(1, 2), groups.map { it.discNumber })

        // Disc 1 gathers A then C (encounter order); disc 2 gathers B.
        assertEquals(listOf(1L, 3L), groups[0].tracks.map { it.id })
        assertEquals(listOf(2L), groups[1].tracks.map { it.id })
        assertTrue(hasMultipleDiscs(groups))

        // Legacy (Flat) regime — unnamespaced "disc_header_$n", byte-identical to
        // pre-Gate-2 production (G2-I1).
        val flatSection = RenderSection(
            sectionIndex = 0,
            isSplit = false,
            headerKey = null,
            headerLabel = null,
            discGroups = groups,
            showDiscHeaders = hasMultipleDiscs(groups),
            // Rite of the Cloven Shelf — Gate 3 widened RenderSection with a `tracks` field
            // (G3-I1's dispatch-ready list); irrelevant to this key-derivation test, so the
            // flat `tracks` fixture passes through unchanged.
            tracks = tracks,
        )
        val flatHeaderKeys = groups.map { flatSection.discHeaderKey(it.discNumber) }
        assertEquals(flatHeaderKeys.size, flatHeaderKeys.toSet().size)
        assertEquals(listOf("disc_header_1", "disc_header_2"), flatHeaderKeys)

        // Namespaced (split) regime — "disc_${sectionIndex}_$n" (G2-I2).
        val splitSection = flatSection.copy(sectionIndex = 3, isSplit = true)
        val splitHeaderKeys = groups.map { splitSection.discHeaderKey(it.discNumber) }
        assertEquals(splitHeaderKeys.size, splitHeaderKeys.toSet().size)
        assertEquals(listOf("disc_3_1", "disc_3_2"), splitHeaderKeys)

        // The two regimes never collide with each other for the same disc numbers.
        assertTrue((flatHeaderKeys + splitHeaderKeys).toSet().size == flatHeaderKeys.size + splitHeaderKeys.size)
    }

    // ── Key-uniqueness precondition (header key ⊥ track-id key) ────────────────

    /**
     * The composable mints disc-header keys via [RenderSection.discHeaderKey] and track
     * keys as the raw Long id. This test proves the namespaced String header keys can
     * NEVER collide with a numeric track id and are unique across discs — in BOTH the
     * legacy (Flat) and namespaced (split) key regimes — the invariant Logis verifies at
     * the LazyColumn boundary, asserted here at its derivation point.
     */
    @Test
    fun `disc header keys are unique and disjoint from track id keys in both regimes`() {
        val tracks = listOf(
            song(1, 1), song(2, 1),
            song(3, 2),
            song(4, 3),
        )
        val groups = groupTracksByDisc(tracks)
        val trackKeys: List<Any> = tracks.map { it.id }

        val flatSection = RenderSection(
            sectionIndex = 0,
            isSplit = false,
            headerKey = null,
            headerLabel = null,
            discGroups = groups,
            showDiscHeaders = hasMultipleDiscs(groups),
            // Rite of the Cloven Shelf — Gate 3 widened RenderSection with a `tracks` field
            // (G3-I1's dispatch-ready list); irrelevant to this key-derivation test, so the
            // flat `tracks` fixture passes through unchanged.
            tracks = tracks,
        )
        val flatHeaderKeys: List<Any> = groups.map { flatSection.discHeaderKey(it.discNumber) }
        assertEquals(flatHeaderKeys.size, flatHeaderKeys.toSet().size)
        assertTrue(flatHeaderKeys.none { it in trackKeys.toSet() })
        assertEquals((flatHeaderKeys + trackKeys).size, (flatHeaderKeys + trackKeys).toSet().size)

        val splitSection = flatSection.copy(sectionIndex = 1, isSplit = true)
        val splitHeaderKeys: List<Any> = groups.map { splitSection.discHeaderKey(it.discNumber) }
        assertEquals(splitHeaderKeys.size, splitHeaderKeys.toSet().size)
        assertTrue(splitHeaderKeys.none { it in trackKeys.toSet() })
        assertEquals((splitHeaderKeys + trackKeys).size, (splitHeaderKeys + trackKeys).toSet().size)

        // Cross-regime + section-header keys — the full combined key set across sections,
        // discs, and tracks a real split render would mint — has no collisions (G2-I2).
        val sectionHeaderKeys: List<Any> = listOf("section_header_0", "section_header_1")
        val allKeys = flatHeaderKeys + splitHeaderKeys + sectionHeaderKeys + trackKeys
        assertEquals(allKeys.size, allKeys.toSet().size)
    }
}
