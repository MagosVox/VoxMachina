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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reunified Annal — P0-B pure-logic proofs.
 *
 * Drives the two extracted top-level functions the album Refrain now depends on:
 *  - [parseOsAlbumArtId] — pulls the OS album id out of a MediaStore album-art URI.
 *  - [mergeAlbumRefrainGroups] — the merge-BEFORE-limit remap/merge/floor/sort/take-N core.
 *
 * These are the load-bearing correctness surfaces for the historical-Refrain recovery:
 * merge-before-limit (a split history/forward pair both below the cut ranking in once
 * summed), remap of a frozen positive OS id onto its current synthetic id, never-
 * misattribute (orphan positive id with no map + no live song → resolves to itself and is
 * left for the caller's live-join null-drop), and SAF-unaffected (negative id never
 * remapped). The stored-display coherence render is proved separately in
 * [SanctumViewModelRenderAlbumRefrainTest]; the DB-bound live-join + end-to-end merge is
 * proved on-device in `SanctumEventDaoTest` / a Room ViewModel test.
 */
class ReunifiedAnnalRefrainMergeTest {

    // A representative negative synthetic id (FilesystemScanPolicy.syntheticAlbumId output).
    private val synthA = -111_111L
    private val synthB = -222_222L
    private val synthSaf = -333_333L

    private fun group(id: Long, plays: Int, name: String? = null, artist: String? = null) =
        AlbumRefrainRow(id = id, plays = plays, displayName = name, displayArtist = artist)

    // ── parseOsAlbumArtId ──

    @Test
    fun parseOsAlbumArtId_extractsTrailingPositiveId() {
        assertEquals(
            42L,
            parseOsAlbumArtId("content://media/external/audio/albumart/42"),
        )
    }

    @Test
    fun parseOsAlbumArtId_nullOrNonAlbumartOrUnparseable_returnsNull() {
        assertNull(parseOsAlbumArtId(null))
        assertNull(parseOsAlbumArtId("content://media/external/audio/media/42"))
        assertNull(parseOsAlbumArtId("content://media/external/audio/albumart/notanumber"))
        assertNull(parseOsAlbumArtId("content://media/external/audio/albumart/"))
        // Negative / zero trailing segment is not a valid OS album id.
        assertNull(parseOsAlbumArtId("content://media/external/audio/albumart/-5"))
        assertNull(parseOsAlbumArtId("content://media/external/audio/albumart/0"))
    }

    @Test
    fun parseOsAlbumArtId_toleratesTrailingQueryOrSegment() {
        assertEquals(7L, parseOsAlbumArtId("content://media/external/audio/albumart/7?param=x"))
        assertEquals(7L, parseOsAlbumArtId("content://media/external/audio/albumart/7/extra"))
    }

    // ── mergeAlbumRefrainGroups ──

    /** Merge-before-limit: history(3) + forward(4) as SEPARATE frozen rows, both below a
     *  top-N=1 cut individually, MERGE to 7 and rank in. Proves the LIMIT fix. */
    @Test
    fun mergeBeforeLimit_splitPairMergesAndRanksIn() {
        val osId = 500L
        val groups = listOf(
            group(osId, plays = 3),                                  // historical, positive OS id
            group(synthA, plays = 4, name = "Bocanada", artist = "Cerati"), // forward, negative synthetic
            group(synthB, plays = 5, name = "Other", artist = "X"),  // an unrelated bigger album
        )
        val osMap = mapOf(osId to synthA) // OS id 500 now resolves to synthetic A

        // topN = 1 would cut the 3-play and 4-play groups individually; merged (7) beats 5.
        val merged = mergeAlbumRefrainGroups(groups, osMap, floor = 3, topN = 1)

        assertEquals(1, merged.size)
        assertEquals(synthA, merged[0].effectiveId)
        assertEquals(7, merged[0].plays)
        assertEquals("Bocanada", merged[0].displayName)
        assertEquals("Cerati", merged[0].displayArtist)
    }

    /** Historical-only album: positive OS id, remapped via the osId map to a current
     *  synthetic id with NO forward stamp → display null, effectiveId is the synthetic id
     *  (caller live-joins to recover the name). */
    @Test
    fun historicalOnly_remapsToSyntheticWithNullDisplay() {
        val osId = 900L
        val groups = listOf(group(osId, plays = 6)) // no stored display (pre-G3 historical)
        val osMap = mapOf(osId to synthA)

        val merged = mergeAlbumRefrainGroups(groups, osMap, floor = 3, topN = 5)

        assertEquals(1, merged.size)
        assertEquals(synthA, merged[0].effectiveId) // recovered target id
        assertEquals(6, merged[0].plays)
        assertNull(merged[0].displayName)            // → caller live-joins for the name
    }

    /** Never-misattribute: an orphan POSITIVE id with no map entry resolves to ITSELF
     *  (not some wrong album) so the caller's live-join can null-drop it. */
    @Test
    fun orphanPositiveId_withNoMapping_resolvesToItself() {
        val orphan = 4242L
        val groups = listOf(group(orphan, plays = 9))
        val merged = mergeAlbumRefrainGroups(groups, emptyMap(), floor = 3, topN = 5)

        assertEquals(1, merged.size)
        assertEquals(orphan, merged[0].effectiveId) // unchanged — never mapped to a wrong id
        assertNull(merged[0].displayName)
    }

    /** SAF unaffected: a negative id is NEVER remapped even if a stray osId map exists. */
    @Test
    fun negativeSafId_isNeverRemapped() {
        val groups = listOf(group(synthSaf, plays = 4, name = "SAF Album", artist = "Y"))
        // A map that (incorrectly) contains the synthetic value as a KEY must not be consulted
        // for negative ids — the branch only looks up positive ids.
        val osMap = mapOf(synthSaf to synthA)

        val merged = mergeAlbumRefrainGroups(groups, osMap, floor = 3, topN = 5)

        assertEquals(1, merged.size)
        assertEquals(synthSaf, merged[0].effectiveId) // kept as-is
        assertEquals("SAF Album", merged[0].displayName)
    }

    /** Forward accrual: a re-keyed album played post-update (negative synthetic id +
     *  stored display) counts with its name — overlaps P0-A at the read side. */
    @Test
    fun forwardAccrual_negativeSyntheticWithStoredDisplay_counted() {
        val groups = listOf(group(synthA, plays = 5, name = "Bocanada", artist = "Cerati"))
        val merged = mergeAlbumRefrainGroups(groups, emptyMap(), floor = 3, topN = 5)

        assertEquals(1, merged.size)
        assertEquals(synthA, merged[0].effectiveId)
        assertEquals(5, merged[0].plays)
        assertEquals("Bocanada", merged[0].displayName)
    }

    /** Floor drops below-threshold merged groups. */
    @Test
    fun floor_dropsBelowThreshold() {
        val groups = listOf(group(synthA, plays = 2, name = "Small", artist = "Z"))
        val merged = mergeAlbumRefrainGroups(groups, emptyMap(), floor = 3, topN = 5)
        assertTrue(merged.isEmpty())
    }

    /** Stored display prefers a forward stamp even when the history row (positive) merges
     *  in first and carries no display. */
    @Test
    fun mergedGroup_prefersNonNullStoredDisplay_regardlessOfOrder() {
        val osId = 700L
        val groups = listOf(
            group(osId, plays = 3),                                    // history first, null display
            group(synthA, plays = 2, name = "Bocanada", artist = "Cerati"), // forward stamp
        )
        val merged = mergeAlbumRefrainGroups(groups, mapOf(osId to synthA), floor = 3, topN = 5)

        assertEquals(1, merged.size)
        assertEquals(5, merged[0].plays)
        assertEquals("Bocanada", merged[0].displayName) // stamp preferred over the null
        assertEquals("Cerati", merged[0].displayArtist)
    }
}
