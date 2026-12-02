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

import com.voxmachinaaudio.player.data.db.sanctum.AlbumRefrainRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Render-boundary proof for the Rite of the Sundered Pressing G3 P0 fixup (Logis #2).
 *
 * The existing `SanctumEventDaoTest::topAlbums_surfaces_forward_denormalized_display_via_max`
 * stops at the DAO and never builds a divergent-artist group. This test drives the ACTUAL
 * render path `computeRefrainState` uses to populate `RefrainState.Ready.albumWorkNames` —
 * [renderStoredAlbumRefrainName] — with a COMPILATION scenario (what the post-fix writer now
 * produces), and asserts the rendered `"Album — Artist"` string is COHERENT: the album-artist,
 * never a per-track-artist Frankenstein.
 *
 * Why this is the render boundary, not a duplicated transform: `computeRefrainState`'s stored-
 * pair branch was extracted verbatim into [renderStoredAlbumRefrainName] (the `?:` live-join
 * fallback stays in the VM because it needs the DAO). This test drives the real production
 * function; a change to the render rule breaks this test.
 */
class SanctumViewModelRenderAlbumRefrainTest {

    /**
     * Compilation coherence — the load-bearing proof.
     *
     * Pre-fix, a "Various Artists" album where the listener played a Cerati track and a
     * Calamaro track produced TWO `sanctum_events` rows sharing one `albumId` (hashed from the
     * shared `albumArtist`) but stamped with DIFFERING raw per-track `albumDisplayArtist`
     * ("Gustavo Cerati" / "Andrés Calamaro"). `topAlbums`' independent `MAX(displayName)` /
     * `MAX(displayArtist)` then mixed a title from one row with an artist from another →
     * "Antología — Gustavo Cerati", silently flipping as more tracks were played.
     *
     * Post-fix, the writer stamps `albumDisplayArtist` from the ALBUM-IDENTITY artist
     * (`albumArtist ?? artist`) — the SAME expression that derives `albumId` — so BOTH rows in
     * the group carry the SAME display pair. This test simulates that post-fix group: the DAO
     * therefore surfaces exactly ONE `AlbumRefrainRow` per group whose pair is constant, and
     * the render emits the coherent album-artist line.
     */
    @Test
    fun compilation_group_renders_coherent_album_artist_never_frankenstein() {
        // What `topAlbums` surfaces for a post-fix compilation group: a single row whose
        // display pair is the album-identity pair (constant across every stamped row in the
        // group, so MAX collapses to it).
        val compilationRow = AlbumRefrainRow(
            id = -42L,
            plays = 7,
            displayName = "Antología",
            displayArtist = "Various Artists",
        )

        val rendered = renderStoredAlbumRefrainName(
            compilationRow.displayName,
            compilationRow.displayArtist,
        )

        assertEquals("Antología — Various Artists", rendered)
        // Guard the Frankenstein it replaces: never a per-track artist.
        assertNull(
            "Refrain must render the album-identity artist, never a per-track artist",
            rendered?.takeIf { it.contains("Gustavo Cerati") || it.contains("Andrés Calamaro") },
        )
    }

    /** Single-artist album: album-artist equals the sole track artist — unchanged render. */
    @Test
    fun single_artist_album_renders_name_and_artist() {
        val rendered = renderStoredAlbumRefrainName("Bocanada", "Gustavo Cerati")
        assertEquals("Bocanada — Gustavo Cerati", rendered)
    }

    /** Blank/absent artist → name only (no dangling " — "). */
    @Test
    fun blank_artist_renders_name_only() {
        assertEquals("Bocanada", renderStoredAlbumRefrainName("Bocanada", null))
        assertEquals("Bocanada", renderStoredAlbumRefrainName("Bocanada", "   "))
    }

    /** Null/blank NAME → null (all-pre-G3 cohort; caller live-joins or null-drops). */
    @Test
    fun blank_name_renders_null_for_livejoin_fallback() {
        assertNull(renderStoredAlbumRefrainName(null, "Gustavo Cerati"))
        assertNull(renderStoredAlbumRefrainName("  ", "Gustavo Cerati"))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Absent Witness — Gate 1 forward-split Sanctum attribution
    // regression (campaign doc Seam 1: "future-only" ruling). After a split re-key
    // (e.g. the CD/vinyl MBID-asymmetry this rite fixes), forward-written Sanctum
    // rows are synthetic-albumId-keyed (NEGATIVE ids) and BYPASS the osId->albumId
    // positive-id remap entirely (`mergeAlbumRefrainGroups`'s `g.id > 0L` guard
    // routes them straight to the `else` branch, unmapped). Each split edition must
    // therefore attribute to its OWN correct current albumId — never merge onto the
    // wrong edition, never merge two editions into one.
    //
    // This drives `mergeAlbumRefrainGroups` directly — the pure remap+merge core
    // `computeAlbumRefrain` calls (SanctumViewModel.kt) — since it is the exact
    // production seam the campaign doc's Seam 1 finding names, and it is JVM-level
    // testable without a DB or Robolectric.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun forward_split_rows_attribute_to_their_own_synthetic_albumId_never_misattribute_or_merge() {
        // Two forward-written groups for what was ONCE one collapsed album, now split into
        // a CD edition and a Vinyl edition by the Absent Witness excision (MBID present on
        // the CD, blank MBID + MEDIA=Vinyl on the vinyl — the exact field defect this rite
        // fixes). Both group ids are NEGATIVE synthetic albumIds (forward path, G3-denorm
        // stamped) — never positive OS ids — so the osId remap map is irrelevant to them.
        val cdAlbumId = -1001L
        val vinylAlbumId = -1002L

        val groups = listOf(
            AlbumRefrainRow(
                id = cdAlbumId,
                plays = 12,
                displayName = "Adore",
                displayArtist = "The Smashing Pumpkins",
            ),
            AlbumRefrainRow(
                id = vinylAlbumId,
                plays = 9,
                displayName = "Adore",
                displayArtist = "The Smashing Pumpkins",
            ),
        )

        // osIdToCurrentAlbumId is built from LIVE MediaStore rows' albumArtUri-embedded OS
        // ids — forward-only synthetic ids never appear as keys here (SAF/filesystem rows
        // have no OS art id either). Empty map models the common forward-only case cleanly.
        val osIdToCurrentAlbumId = emptyMap<Long, Long>()

        val merged = mergeAlbumRefrainGroups(
            groups = groups,
            osIdToCurrentAlbumId = osIdToCurrentAlbumId,
            floor = 1,
            topN = 10,
        )

        val cdMerged = merged.single { it.effectiveId == cdAlbumId }
        val vinylMerged = merged.single { it.effectiveId == vinylAlbumId }

        assertNotEquals(
            "The two split editions must remain on DISTINCT effectiveIds — never merged " +
                "onto one edition's history",
            cdMerged.effectiveId,
            vinylMerged.effectiveId,
        )
        assertEquals("CD edition keeps its own play count, unmixed with vinyl's", 12, cdMerged.plays)
        assertEquals("Vinyl edition keeps its own play count, unmixed with CD's", 9, vinylMerged.plays)

        // Render each group's stored pair — both attribute to the SAME album/artist text
        // (same underlying album, different edition) but crucially via DISTINCT effectiveId
        // keys, so a caller resolving per-edition (e.g. live-join fallback) never crosses
        // wires between the two editions.
        assertEquals("Adore — The Smashing Pumpkins", renderStoredAlbumRefrainName(cdMerged.displayName, cdMerged.displayArtist))
        assertEquals("Adore — The Smashing Pumpkins", renderStoredAlbumRefrainName(vinylMerged.displayName, vinylMerged.displayArtist))
    }

    @Test
    fun forward_row_written_before_its_albums_split_falls_through_to_null_drop_never_misattributes() {
        // Delta-pass precision case (campaign doc Seam 1): a forward row written BEFORE its
        // album's split carries the PRE-SPLIT collapsed negative id. That id is not a key in
        // osIdToCurrentAlbumId (which only ever maps POSITIVE OS ids) and is itself negative,
        // so mergeAlbumRefrainGroups keeps it as its own unmapped group — it does NOT get
        // silently folded onto either post-split edition's current id. The call site then
        // null-drops it on live-join miss (SanctumViewModel.computeAlbumRefrain) — safe
        // absence, never wrong-edition attribution.
        val preSplitCollapsedId = -500L

        val groups = listOf(
            AlbumRefrainRow(id = preSplitCollapsedId, plays = 3, displayName = null, displayArtist = null),
        )

        val merged = mergeAlbumRefrainGroups(
            groups = groups,
            osIdToCurrentAlbumId = emptyMap(),
            floor = 1,
            topN = 10,
        )

        val onlyGroup = merged.single()
        assertEquals(
            "A negative pre-split id is never remapped (only positive OS ids are looked up) " +
                "— it is kept as its own distinct, un-mergeable group",
            preSplitCollapsedId,
            onlyGroup.effectiveId,
        )
        // No stored pair (pre-G3 shape here) — the render step null-drops rather than
        // fabricating an attribution to either post-split edition.
        assertNull(renderStoredAlbumRefrainName(onlyGroup.displayName, onlyGroup.displayArtist))
    }
}
