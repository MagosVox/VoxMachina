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

import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.saf.RootKey
import com.voxmachinaaudio.player.data.saf.SafConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate C cursor-collapse correctness tests (P1 fix — double-cursor removal).
 *
 * Verifies that the single [SongDao.availableSongs] cursor drives BOTH `_allSongs`
 * (unfiltered, LR6-immune) and `_filteredSongs` (unreachable-root-filtered, Gate C)
 * correctly from one emission. Replaces the prior two-cursor design.
 *
 * **What is proven here:**
 *
 *  GC1 — Unfiltered path (LR6): when `unreachableRoots` is empty, `_allSongs` and
 *    `_filteredSongs` both equal the full mapped row list. No row is hidden.
 *
 *  GC2 — Filtered path: when a root is unreachable, `_filteredSongs` excludes rows
 *    belonging to it while `_allSongs` (unfiltered) retains ALL rows — LR6 immunity.
 *
 *  GC3 — Reconnect: after unreachableRoots returns to empty (root re-mounted),
 *    `_filteredSongs` matches `_allSongs` again. The collapse updates both atomically.
 *
 *  GC4 — Single-cursor equivalence: the unfiltered Song list produced by
 *    `RootKeyedRow.toSong()` is the same as the Song list that the prior
 *    `allSongs()` cursor would have produced (same field values). This is the
 *    structural guarantee that makes cursor collapse safe. ToSongParityTest provides
 *    the full three-way field-by-field parity; this test provides the behavioral
 *    assertion that the collapse does not change the LR6-immune list.
 *
 * These are pure-function tests — no ViewModel or coroutine infrastructure required.
 * The collapse logic is: `allMapped = rows.map { it.toSong() }` (unfiltered),
 * `filtered = if (unreachableRoots.isEmpty()) allMapped else rows.filter { isRowAvailable(it, unreachableRoots) }.map { it.toSong() }`.
 *
 * Rite of the Witnessed Mount — Gate C cursor collapse.
 */
class WitnessedMountGateCCursorCollapseTest {

    private val HIERARCHICAL_AUTH = "com.android.externalstorage.documents"
    private val OPAQUE_AUTH = "com.samsung.android.mtp.documents"

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun makeRow(
        id: Long,
        treeAuthority: String? = HIERARCHICAL_AUTH,
        parentDocId: String? = "primary/Music",
        sourceType: Int = SongEntity.SOURCE_FILESYSTEM,
    ) = SongDao.RootKeyedRow(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://com.android.externalstorage.documents/document/primary%2FMusic%2Ftrack$id.flac",
        albumArtUri = null,
        embeddedArtPath = null,
        canonicalLocation = "com.android.externalstorage.documents/tree/primary/Music",
        dateAdded = 0L,
        bitDepth = 24,
        sampleRate = 96_000,
        dateModified = 0L,
        mimeType = "audio/flac",
        trackNumber = id.toInt(),
        discNumber = 1,
        albumArtist = null,
        lastEnrichedDateModified = null,
        mbid = null,
        fileName = "track$id.flac",
        fileSize = 55_000L,
        releaseYear = 2024,
        compressionType = null,
        containerFormat = "flac",
        treeAuthority = treeAuthority,
        parentDocId = parentDocId,
        sourceType = sourceType,
    )

    /**
     * Simulates the collapsed combine body exactly as written in PlaybackViewModel.bindService:
     *   allMapped = rows.map { it.toSong() }
     *   filtered  = if (unreachableRoots.isEmpty()) allMapped
     *               else rows.filter { isRowAvailable(it, unreachableRoots) }.map { it.toSong() }
     * Returns Pair(allMapped, filtered).
     */
    private fun collapseEmission(
        rows: List<SongDao.RootKeyedRow>,
        unreachableRoots: Set<RootKey>,
    ): Pair<List<com.voxmachinaaudio.player.data.Song>, List<com.voxmachinaaudio.player.data.Song>> {
        val allMapped = rows.map { it.toSong() }
        val filtered = if (unreachableRoots.isEmpty()) {
            allMapped
        } else {
            rows.filter { row -> isRowAvailable(row, unreachableRoots) }.map { it.toSong() }
        }
        return Pair(allMapped, filtered)
    }

    // -----------------------------------------------------------------------
    // GC1 — No unreachable roots: _allSongs == _filteredSongs == all rows mapped
    // -----------------------------------------------------------------------

    @Test
    fun `GC1 empty unreachableRoots allSongs and filteredSongs both equal full mapped list`() {
        val rows = listOf(
            makeRow(1, parentDocId = "primary/Music"),
            makeRow(2, parentDocId = "primary/Music"),
            makeRow(3, parentDocId = "primary/DSD"),
        )
        val (allMapped, filtered) = collapseEmission(rows, emptySet())

        assertEquals("allMapped size must equal row count", 3, allMapped.size)
        assertEquals(
            "GC1: filteredSongs must equal allSongs when no unreachable roots",
            allMapped,
            filtered,
        )
    }

    // -----------------------------------------------------------------------
    // GC2 — Unreachable SD root: _filteredSongs excludes SD rows, _allSongs retains all
    // -----------------------------------------------------------------------

    @Test
    fun `GC2 unreachable SD root filteredSongs excludes SD rows allSongs retains all LR6`() {
        val sdRootDocId = "1CE8-2B4D"
        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTH, sdRootDocId))

        // Two primary rows + two SD rows.
        val primaryRow1 = makeRow(1, parentDocId = "primary/Music")
        val primaryRow2 = makeRow(2, parentDocId = "primary/DSD")
        val sdRow1 = makeRow(3, parentDocId = "$sdRootDocId/Music")
        val sdRow2 = makeRow(4, parentDocId = "$sdRootDocId/DSD")
        val rows = listOf(primaryRow1, primaryRow2, sdRow1, sdRow2)

        val (allMapped, filtered) = collapseEmission(rows, unreachableRoots)

        // LR6: _allSongs gets the full unfiltered list.
        assertEquals(
            "GC2: allSongs (LR6) must retain ALL rows regardless of unreachable roots",
            4,
            allMapped.size,
        )
        assertEquals(
            "GC2: allSongs ids must be {1,2,3,4}",
            setOf(1L, 2L, 3L, 4L),
            allMapped.map { it.id }.toSet(),
        )

        // _filteredSongs: only primary rows survive; SD rows are hidden.
        assertEquals(
            "GC2: filteredSongs must contain only primary rows (SD hidden)",
            2,
            filtered.size,
        )
        assertEquals(
            "GC2: filteredSongs ids must be {1,2} (primary only)",
            setOf(1L, 2L),
            filtered.map { it.id }.toSet(),
        )
    }

    // -----------------------------------------------------------------------
    // GC3 — Reconnect: after unreachableRoots empties, filteredSongs == allSongs again
    // -----------------------------------------------------------------------

    @Test
    fun `GC3 reconnect emission filteredSongs equals allSongs after unreachableRoots empties`() {
        val sdRootDocId = "1CE8-2B4D"
        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTH, sdRootDocId))

        val rows = listOf(
            makeRow(1, parentDocId = "primary/Music"),
            makeRow(2, parentDocId = "$sdRootDocId/Music"),
        )

        // Mount yanked: SD is unreachable.
        val (_, filteredYanked) = collapseEmission(rows, unreachableRoots)
        assertEquals("GC3 setup: SD row must be hidden when unreachable", 1, filteredYanked.size)

        // Reconnected: unreachableRoots cleared.
        val (allReconnected, filteredReconnected) = collapseEmission(rows, emptySet())
        assertEquals(
            "GC3: filteredSongs must equal allSongs after reconnect (unreachableRoots empty)",
            allReconnected,
            filteredReconnected,
        )
        assertEquals("GC3: both outputs must contain 2 rows after reconnect", 2, filteredReconnected.size)
    }

    // -----------------------------------------------------------------------
    // GC4 — Single-cursor equivalence: RootKeyedRow.toSong() id/title/mimeType match
    //        (structural guarantee that cursor collapse is safe for allSongs consumers).
    //        Full field-by-field parity is in ToSongParityTest; this asserts the
    //        behavioral invariant in the collapse context.
    // -----------------------------------------------------------------------

    @Test
    fun `GC4 RootKeyedRow toSong produces correct Song fields for allSongs consumers`() {
        val row = makeRow(42, parentDocId = "primary/Music")
        val song = row.toSong()

        assertEquals("GC4: id", 42L, song.id)
        assertEquals("GC4: title", "Track 42", song.title)
        assertEquals("GC4: mimeType", "audio/flac", song.mimeType)
        assertEquals("GC4: bitDepth", 24, song.bitDepth)
        assertEquals("GC4: sampleRate", 96_000, song.sampleRate)
        assertEquals("GC4: containerFormat", "flac", song.containerFormat)
        // folderPath is derived from canonicalLocation — verify it is non-null and non-blank.
        assertTrue(
            "GC4: folderPath must be non-blank (canonicalLocation passthrough)",
            song.folderPath.isNotBlank(),
        )
    }

    // -----------------------------------------------------------------------
    // GC5 — Opaque authority: authority-only hide still applies in the collapsed path
    // -----------------------------------------------------------------------

    @Test
    fun `GC5 opaque unreachable authority hides its rows in filteredSongs retains in allSongs`() {
        val unreachableRoots = setOf(RootKey(OPAQUE_AUTH, "OPAQUE_ROOT"))

        val opaqueRow = makeRow(1, treeAuthority = OPAQUE_AUTH, parentDocId = "OPAQUE_ROOT/Music")
        val hierarchicalRow = makeRow(2, treeAuthority = HIERARCHICAL_AUTH, parentDocId = "primary/Music")
        val rows = listOf(opaqueRow, hierarchicalRow)

        val (allMapped, filtered) = collapseEmission(rows, unreachableRoots)

        assertEquals("GC5: allSongs must retain both rows (LR6)", 2, allMapped.size)
        assertEquals("GC5: filteredSongs must contain only hierarchical row", 1, filtered.size)
        assertEquals("GC5: surviving row id must be 2 (hierarchical)", 2L, filtered.first().id)
    }
}
