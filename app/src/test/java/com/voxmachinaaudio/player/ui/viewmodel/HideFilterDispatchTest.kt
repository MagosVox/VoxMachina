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
import com.voxmachinaaudio.player.data.saf.RootKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [isRowAvailable] — Gate C hide-filter dispatch (LR5).
 *
 * [isRowAvailable] is a package-level function in the `ui.viewmodel` package, extracted
 * from PlaybackViewModel for testability. It implements the LR5 provider-class dispatch:
 *
 *  - **Opaque (all non-hierarchical authorities):** row hidden if its [treeAuthority] matches
 *    ANY unreachable root's authority. Sibling-root over-hide accepted (opaque docIds have no
 *    hierarchical structure to narrow the scope).
 *
 *  - **Hierarchical ([SafConstants.HIERARCHICAL_DOCID_AUTHORITIES], e.g.
 *    `com.android.externalstorage.documents`):** row hidden only if its [parentDocId]
 *    starts with `"$rootDocId/"` or equals `rootDocId`. This scopes the hide to ONLY the
 *    unreachable root's subtree — the AOSP primary+SD over-hide guard.
 *
 *  - **MediaStore-origin rows ([SongEntity.SOURCE_MEDIASTORE]):** always visible (LR3
 *    fail-open) regardless of coordinates — origin is determined by [SongDao.RootKeyedRow.sourceType],
 *    the canonical field, NOT by coordinate-nullness (Rite of the Reachable File, FIX 1: since
 *    that rite scan-time-populates coordinates on MediaStore rows, coordinate-nullness is no
 *    longer a reliable origin signal). Null-coordinate rows remain a SECONDARY fail-open
 *    safety net for any row (e.g. filesystem-origin rows transiently lacking coordinates).
 *
 * Tests:
 *  TD1 — opaque authority root unreachable → its rows hidden.
 *  TD2 — hierarchical authority, SD root unreachable → only SD rows hidden (primary NOT hidden).
 *  TD3 — reconnect: empty unreachableRoots → all rows visible.
 *  TD4 — MediaStore-origin row WITH coordinates (post-Reachable-File shape) fails open via sourceType.
 *  TD4b — null parentDocId row (secondary safety net) is always visible.
 *  TD4c — null treeAuthority row (secondary safety net) is always visible.
 *  TD5 — hierarchical parent-prefix match (nested subdir row hidden correctly).
 *  TD6 — opaque: sibling root on same authority hidden by authority-only match.
 *  TD7 — hierarchical: authority match with non-matching prefix → row NOT hidden.
 *
 * Rite of the Witnessed Mount — Gate C.
 */
class HideFilterDispatchTest {

    // ---- Authority constants matching production ----
    private val HIERARCHICAL_AUTHORITY = "com.android.externalstorage.documents"
    private val OPAQUE_AUTHORITY = "com.samsung.android.mtp.documents"

    // -----------------------------------------------------------------------
    // TD1 — opaque authority: rows hidden via authority-only match
    // -----------------------------------------------------------------------

    @Test
    fun `TD1 opaque root unreachable hides rows via authority-only match`() {
        val unreachableRoot = RootKey(OPAQUE_AUTHORITY, "DEAD_ROOT")
        val unreachableRoots = setOf(unreachableRoot)

        // A row from the Samsung-class opaque provider.
        val row = fakeRow(treeAuthority = OPAQUE_AUTHORITY, parentDocId = "DEAD_ROOT/Music")

        assertFalse(
            "Row from opaque unreachable authority must be hidden",
            isRowAvailable(row, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // TD2 — AOSP primary+SD over-hide guard (hierarchical, LR5)
    //        SD root unreachable → SD rows hidden; primary rows NOT hidden
    // -----------------------------------------------------------------------

    @Test
    fun `TD2 hierarchical SD root unreachable primary rows survive`() {
        // SD has rootDocId = "1CE8-2B4D" on externalstorage authority.
        val sdRootDocId = "1CE8-2B4D"
        val primaryRootDocId = "primary"

        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTHORITY, sdRootDocId))

        // SD row: parentDocId starts with "$sdRootDocId/".
        val sdRow = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = "$sdRootDocId/Music",
        )
        // Primary row: parentDocId starts with "$primaryRootDocId/".
        val primaryRow = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = "$primaryRootDocId/Music",
        )

        assertFalse(
            "SD row must be hidden when SD root is unreachable",
            isRowAvailable(sdRow, unreachableRoots),
        )
        assertTrue(
            "Primary row must NOT be hidden when only SD root is unreachable (over-hide guard)",
            isRowAvailable(primaryRow, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // TD3 — reconnect: empty unreachableRoots → all rows visible
    // -----------------------------------------------------------------------

    @Test
    fun `TD3 empty unreachableRoots makes all rows visible`() {
        val unreachableRoots = emptySet<RootKey>()

        val opaqueRow = fakeRow(treeAuthority = OPAQUE_AUTHORITY, parentDocId = "ROOT/dir")
        val hierarchicalRow = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = "primary/Music",
        )

        assertTrue(
            "Opaque row must be visible when unreachableRoots is empty",
            isRowAvailable(opaqueRow, unreachableRoots),
        )
        assertTrue(
            "Hierarchical row must be visible when unreachableRoots is empty",
            isRowAvailable(hierarchicalRow, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // TD4 — MediaStore-origin rows fail open via sourceType (LR3, post-Reachable-File)
    // -----------------------------------------------------------------------

    @Test
    fun `TD4 mediaStore origin row with coordinates still fails open via sourceType`() {
        // Post-Reachable-File shape: MediaStore rows now carry SCAN-TIME-ASSIGNED SAF
        // coordinates (treeAuthority/parentDocId non-null) for write-back addressing.
        // Origin fail-open must key on sourceType, NOT coordinate-nullness — else this
        // row would wrongly be hidden by the hierarchical root-key match below (Gate C
        // LR3 regression, FIX 1).
        val rootDocId = "1CE8-2B4D"
        val row = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = "$rootDocId/Music", // would match the unreachable root's prefix
            sourceType = SongEntity.SOURCE_MEDIASTORE,
        )
        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTHORITY, rootDocId))

        assertTrue(
            "MediaStore-origin row must stay visible (LR3 fail-open by sourceType) even " +
                "though it now carries coordinates that would otherwise match the unreachable root",
            isRowAvailable(row, unreachableRoots),
        )
    }

    @Test
    fun `TD4b null parentDocId row is always visible (secondary safety net)`() {
        // Secondary safety net: a filesystem-origin row genuinely lacking a coordinate
        // (e.g. transient revoke-before-resync) must still fail open even though its
        // sourceType is NOT MediaStore.
        val row = fakeRow(
            treeAuthority = OPAQUE_AUTHORITY,
            parentDocId = null,
            sourceType = SongEntity.SOURCE_FILESYSTEM,
        )
        val unreachableRoots = setOf(RootKey(OPAQUE_AUTHORITY, "ROOT"))

        assertTrue(
            "Null parentDocId row must be visible (secondary null-coordinate fail-open)",
            isRowAvailable(row, unreachableRoots),
        )
    }

    @Test
    fun `TD4c null treeAuthority row is always visible (secondary safety net)`() {
        // Secondary safety net: a filesystem-origin row with a null authority must still
        // fail open even though its sourceType is NOT MediaStore.
        val row = fakeRow(
            treeAuthority = null,
            parentDocId = "ROOT/Music",
            sourceType = SongEntity.SOURCE_FILESYSTEM,
        )
        val unreachableRoots = setOf(
            RootKey(OPAQUE_AUTHORITY, "ANY_ROOT"),
            RootKey(HIERARCHICAL_AUTHORITY, "primary"),
        )

        assertTrue(
            "Null-treeAuthority row must always be visible (secondary null-coordinate fail-open)",
            isRowAvailable(row, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // TD5 — hierarchical: nested subdir row is correctly hidden
    // -----------------------------------------------------------------------

    @Test
    fun `TD5 hierarchical subdir row hidden when root is unreachable`() {
        val rootDocId = "1CE8-2B4D"
        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTHORITY, rootDocId))

        // Row in a nested subdirectory: parentDocId = "$rootDocId/Albums/ArtistName".
        val nestedRow = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = "$rootDocId/Albums/ArtistName",
        )

        assertFalse(
            "Nested subdir row must be hidden when its root is unreachable",
            isRowAvailable(nestedRow, unreachableRoots),
        )
    }

    @Test
    fun `TD5b hierarchical rootDocId-exact parentDocId row is hidden`() {
        // Row whose parentDocId exactly equals the rootDocId (top-level file).
        val rootDocId = "1CE8-2B4D"
        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTHORITY, rootDocId))

        val topLevelRow = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = rootDocId, // Exact match.
        )

        assertFalse(
            "Top-level row (parentDocId == rootDocId) must be hidden when root is unreachable",
            isRowAvailable(topLevelRow, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // TD6 — opaque: row hidden when any unreachable root shares its authority
    // -----------------------------------------------------------------------

    @Test
    fun `TD6 opaque sibling root unhides rows when sibling authority becomes reachable`() {
        // Two roots on the same opaque authority: R1 unreachable, R2 reachable.
        // Since opaque dispatch is authority-granularity, R2's rows are ALSO hidden
        // (accepted over-hide tradeoff, R11 conservative semantic, LR5).
        val unreachableRoot = RootKey(OPAQUE_AUTHORITY, "R1_DEAD")
        val unreachableRoots = setOf(unreachableRoot)

        // Row that belongs to R2 (reachable sibling).
        val siblingRow = fakeRow(
            treeAuthority = OPAQUE_AUTHORITY,
            parentDocId = "R2_LIVE/Music", // Different rootDocId than R1_DEAD.
        )

        // Opaque: authority match → hidden regardless of rootDocId difference.
        assertFalse(
            "Opaque sibling row hidden when any root on its authority is unreachable (R11 accepted)",
            isRowAvailable(siblingRow, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // TD7 — hierarchical: authority match without prefix match → row NOT hidden
    // -----------------------------------------------------------------------

    @Test
    fun `TD7 hierarchical authority match but wrong prefix does not hide row`() {
        // Two hierarchical roots on externalstorage: primary (unreachable), SD (reachable).
        val primaryRootDocId = "primary"
        val sdRootDocId = "1CE8-2B4D"
        val unreachableRoots = setOf(RootKey(HIERARCHICAL_AUTHORITY, primaryRootDocId))

        // SD row: parentDocId starts with "$sdRootDocId/".
        val sdRow = fakeRow(
            treeAuthority = HIERARCHICAL_AUTHORITY,
            parentDocId = "$sdRootDocId/Music",
        )

        assertTrue(
            "Hierarchical SD row must NOT be hidden when only primary root is unreachable",
            isRowAvailable(sdRow, unreachableRoots),
        )
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Build a minimal [SongDao.RootKeyedRow] for testing [isRowAvailable].
     * [treeAuthority], [parentDocId], and [sourceType] matter for dispatch; all other
     * fields are set to inert defaults. Defaults to [SongEntity.SOURCE_FILESYSTEM] so
     * existing root-key-dispatch tests (TD1/TD2/TD3/TD5/TD6/TD7) keep exercising the
     * coordinate-based logic rather than the sourceType fail-open short-circuit.
     */
    private fun fakeRow(
        treeAuthority: String?,
        parentDocId: String?,
        sourceType: Int = SongEntity.SOURCE_FILESYSTEM,
    ): SongDao.RootKeyedRow = SongDao.RootKeyedRow(
        id = 1L,
        title = "Test Track",
        artist = "Test Artist",
        album = "Test Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://fake/1",
        albumArtUri = null,
        embeddedArtPath = null,
        canonicalLocation = "com.test.provider/tree/ROOT/file.flac",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 0L,
        mimeType = "audio/flac",
        trackNumber = null,
        discNumber = null,
        albumArtist = null,
        lastEnrichedDateModified = null,
        mbid = null,
        fileName = "file.flac",
        fileSize = null,
        releaseYear = null,
        compressionType = null,
        containerFormat = null,
        treeAuthority = treeAuthority,
        parentDocId = parentDocId,
        sourceType = sourceType,
    )
}
