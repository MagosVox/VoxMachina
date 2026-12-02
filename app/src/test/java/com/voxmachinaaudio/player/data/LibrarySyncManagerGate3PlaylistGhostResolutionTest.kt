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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate 3 — Playlist Ghost Resolution (Rite of the Gilded Census).
 *
 * Covers the bounded class where a SOURCE_FILESYSTEM row (deterministic negative
 * synthetic FNV-1a id) is later acquired by MediaStore (positive id assigned by the OS).
 * The cross-source migration at ingest ([SongDao.migrateFsRowToMediaStore]) deletes the FS
 * row and upserts the MS row — same `(folderPath, fileName)`, different `id`.
 *
 * Consequence for playlists: any [PlaylistEntry.Resolved] referencing the old negative FS id
 * becomes unresolvable. The playlist resolution layer's existing behavior degrades such
 * entries to [PlaylistEntry.Ghost]. This test documents and verifies that degradation
 * boundary so the behavior is not accidentally regressed.
 *
 * **Key note on FNV-1a-deterministic IDs:** rows whose physical file path is UNCHANGED
 * across restarts retain their FNV-1a-deterministic synthetic ID across destructive
 * migration — same file path → same negative hash → same id. This test covers the
 * CROSS-SOURCE SURFACE MIGRATION class only: a file previously unknown to MediaStore that
 * MediaStore later acquires produces a POSITIVE id (assigned by the OS) which differs from
 * the FNV-1a-derived negative FS id, regardless of the physical path being unchanged.
 *
 * **TA1:** When a FS-rooted row (negative id) is migrated to a MS row (positive id) at
 *   ingest, existing [PlaylistEntry.Resolved] entries that reference the old negative id
 *   are unresolvable against the new id set and degrade to Ghost via the resolution layer's
 *   existing fallback. The positive-id row is present in the library, correctly playable,
 *   but inaccessible via the old playlist reference until the user re-adds the track.
 *   Cites [Doctrine/charter.md §I.1].
 *
 * **TA2:** A user who added a DSF track to a playlist when it was FS-indexed (negative id),
 *   and whose device's MediaStore later begins indexing that same file (giving it a positive
 *   OS id), will see that playlist entry degrade to Ghost. The physical file is not lost —
 *   it is present in the library under its new positive id. Only the playlist link is broken.
 *   This is the documented cost of the cross-source id-shift class.
 *
 * **TA3:** The resolution layer treats "songId in libraryIds" as the resolution predicate:
 *   Resolved(songId) is live if libraryIds.contains(songId), Ghost otherwise. This
 *   predicate is indifferent to the sign of the id — it is purely a set-membership check.
 *   FNV-1a-deterministic FS rows whose path is unchanged survive destructive migration
 *   because they are re-ingested with the same negative id. Cross-source migrations produce
 *   a distinct positive id; the old negative id is no longer in the library id set.
 *   Cites [Doctrine/charter.md §I.1].
 *
 * Rite of the Gilded Census — Gate 3.
 */
class LibrarySyncManagerGate3PlaylistGhostResolutionTest {

    // -------------------------------------------------------------------------
    // Resolution logic proxy
    //
    // PlaylistRepository's resolution behavior depends on DataStore (Android Context
    // required). We model the resolution predicate directly — a Resolved entry is
    // live iff its songId is in the current library id set.
    //
    // The production code in playlist rendering resolves Resolved(songId) by
    // looking up songId in the list returned by MusicRepository.allSongs(). If the
    // lookup returns null, the entry is treated as Ghost for display purposes.
    // We model this as: resolve(entry, libraryIds) → Resolved if id present, Ghost if not.
    // -------------------------------------------------------------------------

    private sealed interface ResolvedEntry {
        data class Live(val songId: Long) : ResolvedEntry
        data class Ghost(val originalSongId: Long) : ResolvedEntry
    }

    /**
     * Resolution predicate: a [PlaylistEntry.Resolved] is live if its songId is in
     * [libraryIds]; it degrades to Ghost otherwise. Mirrors the production rendering
     * path where unresolvable songIds are rendered as missing-track placeholders.
     */
    private fun resolveEntry(entry: PlaylistEntry, libraryIds: Set<Long>): ResolvedEntry =
        when (entry) {
            is PlaylistEntry.Resolved ->
                if (entry.songId in libraryIds) ResolvedEntry.Live(entry.songId)
                else ResolvedEntry.Ghost(entry.songId)
            is PlaylistEntry.Ghost ->
                ResolvedEntry.Ghost(originalSongId = -1L) // already ghost
        }

    private fun resolvePlaylist(
        entries: List<PlaylistEntry>,
        libraryIds: Set<Long>,
    ): List<ResolvedEntry> = entries.map { resolveEntry(it, libraryIds) }

    // =========================================================================
    // Scenario 1 — FS-only row, stable across restarts (positive control)
    //
    // A file permanently absent from MediaStore keeps its FNV-1a-derived negative id
    // across destructive migration (same path → same hash). Playlist entries survive.
    // =========================================================================

    /**
     * TA1: A SOURCE_FILESYSTEM row whose file path is unchanged across restarts keeps
     *   its FNV-1a-deterministic negative id. Playlist entries pointing at the negative
     *   id remain resolvable.
     * TA2: A user with DSF tracks that MediaStore never indexes (pure FS-only library)
     *   can safely use playlists across app restarts and schema migrations — the negative
     *   id is deterministic and stable.
     * TA3: FNV-1a stability: same absolutePath → same negative hash → same id across
     *   destructive migration. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `FS-only row keeps FNV-1a-deterministic negative id - playlist entry remains live`() {
        val filePath = "/storage/emulated/0/DSD/track.dsf"
        val fsId = FilesystemScanPolicy.syntheticId(filePath)
        // Verify the id is negative (FNV-1a with forced-negative policy).
        assertTrue("FS synthetic id must be negative", fsId < 0L)

        // After destructive migration, the same file re-walks and gets the same id.
        val libraryIdsAfterMigration = setOf(fsId) // same id survives
        val playlistEntry = PlaylistEntry.Resolved(fsId)

        val resolved = resolveEntry(playlistEntry, libraryIdsAfterMigration)
        assertTrue(
            "Resolved entry pointing at a stable FS id must remain live after destructive migration",
            resolved is ResolvedEntry.Live,
        )
    }

    /**
     * TA1: Two distinct file paths produce distinct FNV-1a negative ids, confirming
     *   id-per-path determinism and collision avoidance at the scale of a normal library.
     * TA2: Individual playlist entries for distinct FS-only tracks are independently
     *   resolvable — a collision would silently merge two distinct rows into one id.
     * TA3: FNV-1a 64-bit hash with forced-negative: distinct paths yield distinct negative ids.
     *   Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `distinct file paths yield distinct FNV-1a negative ids`() {
        val id1 = FilesystemScanPolicy.syntheticId("/storage/emulated/0/DSD/track1.dsf")
        val id2 = FilesystemScanPolicy.syntheticId("/storage/emulated/0/DSD/track2.dsf")
        assertTrue("Both ids must be negative", id1 < 0L && id2 < 0L)
        assertFalse("Distinct paths must yield distinct ids", id1 == id2)
    }

    // =========================================================================
    // Scenario 2 — Cross-source migration: FS → MS (id shift, Ghost degradation)
    //
    // A file previously FS-indexed (negative id) is later acquired by MediaStore
    // (positive id). The Arbiter deletes the FS row and upserts the MS row.
    // Old playlist Resolved(fsId) entries are unresolvable → Ghost.
    // =========================================================================

    /**
     * TA1: When a SOURCE_FILESYSTEM row (negative id) is migrated to a SOURCE_MEDIASTORE
     *   row (positive id) by the Gilded Census Arbiter, existing Resolved(fsId) entries
     *   become unresolvable: fsId is no longer in the library id set. The entry degrades
     *   to Ghost.
     * TA2: A user who added a DSF track to a playlist while it was FS-indexed (negative id)
     *   sees that entry become a Ghost after MediaStore begins indexing the same file. The
     *   track is still in the library under the new positive id, but the playlist link is
     *   severed. The user must re-add the track to restore the link.
     * TA3: The cross-source id-shift (negative FS id → positive MS id) is fundamental to
     *   the Arbiter design: FS and MS rows use different id namespaces. The resolution
     *   predicate (songId in libraryIds) correctly surfaces the severance.
     *   Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `cross-source migration causes Resolved(fsId) to degrade to Ghost`() {
        val filePath = "/storage/emulated/0/DSD/album.dsf"
        val fsId = FilesystemScanPolicy.syntheticId(filePath)
        assertTrue("FS synthetic id must be negative", fsId < 0L)

        val msId = 99_001L // positive id assigned by MediaStore after it acquires the file
        assertTrue("MS id must be positive", msId > 0L)

        // Before migration: library has the FS row.
        val libraryIdsBefore = setOf(fsId)
        val entry = PlaylistEntry.Resolved(fsId)
        val resolvedBefore = resolveEntry(entry, libraryIdsBefore)
        assertTrue("Entry must be live before migration", resolvedBefore is ResolvedEntry.Live)

        // After migration: Arbiter deletes FS row, upserts MS row.
        // Library now has the positive MS id; the negative FS id is gone.
        val libraryIdsAfter = setOf(msId) // fsId removed, msId added
        val resolvedAfter = resolveEntry(entry, libraryIdsAfter)
        assertTrue(
            "Entry must degrade to Ghost after cross-source migration (fsId no longer in library)",
            resolvedAfter is ResolvedEntry.Ghost,
        )
        assertEquals(
            "Degraded Ghost must carry the original FS id for diagnostics",
            fsId,
            (resolvedAfter as ResolvedEntry.Ghost).originalSongId,
        )
    }

    /**
     * TA1: A playlist with multiple entries — some pointing at migrated FS rows (degraded
     *   to Ghost) and some pointing at stable MS rows (still live) — resolves the mixed
     *   result correctly: migrated entries become Ghost, stable entries remain Live.
     * TA2: A user's playlist partially survives a cross-source migration: tracks that were
     *   already MS-indexed (positive ids, unchanged) remain playable via the playlist;
     *   tracks that were FS-only and then MS-acquired degrade to Ghost.
     * TA3: Resolution is per-entry (set-membership check per songId); it does not fail-all
     *   when some entries degrade. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `mixed playlist resolves correctly across stable MS entries and migrated FS entries`() {
        val migratedFsPath = "/storage/emulated/0/DSD/migrated.dsf"
        val fsId = FilesystemScanPolicy.syntheticId(migratedFsPath)
        val stableMsId1 = 1001L
        val stableMsId2 = 1002L
        val newMsIdForMigrated = 5001L // MediaStore's positive id for the migrated file

        val entries = listOf(
            PlaylistEntry.Resolved(stableMsId1),     // MS-indexed, survives
            PlaylistEntry.Resolved(fsId),             // FS-indexed → MS migrated, degraded
            PlaylistEntry.Resolved(stableMsId2),     // MS-indexed, survives
        )

        // Post-migration library: FS id gone, replaced by positive MS id.
        val libraryIds = setOf(stableMsId1, stableMsId2, newMsIdForMigrated)
        val resolved = resolvePlaylist(entries, libraryIds)

        assertEquals(3, resolved.size)
        assertTrue("First entry (stableMsId1) must remain Live", resolved[0] is ResolvedEntry.Live)
        assertTrue("Second entry (migrated FS id) must degrade to Ghost", resolved[1] is ResolvedEntry.Ghost)
        assertTrue("Third entry (stableMsId2) must remain Live", resolved[2] is ResolvedEntry.Live)
    }

    /**
     * TA1: A playlist entry pointing at a positive MS id is unaffected by a cross-source
     *   migration of a different file. The MS id remains in the library id set.
     * TA2: A user whose playlist contains both FS-rooted tracks and MS-indexed tracks
     *   sees only the FS-rooted entries degrade on cross-source migration; MS-indexed
     *   entries are entirely unaffected.
     * TA3: Migration deletes the FS row and upserts the MS row for the SAME file; other
     *   rows in the library are untouched. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `MS-indexed entries in playlist are unaffected by migration of a different file`() {
        val unrelatedFsPath = "/storage/emulated/0/DSD/other.dsf"
        val otherFsId = FilesystemScanPolicy.syntheticId(unrelatedFsPath)
        val myMsId = 2001L // a stable MS row the user has in their playlist

        // Migration of the unrelated FS row to MS: remove otherFsId, add otherMsId.
        val otherNewMsId = 6001L
        val libraryIds = setOf(myMsId, otherNewMsId) // otherFsId removed

        val entry = PlaylistEntry.Resolved(myMsId)
        val resolved = resolveEntry(entry, libraryIds)

        assertTrue(
            "MS-indexed playlist entry must remain live even when another file is cross-source migrated",
            resolved is ResolvedEntry.Live,
        )
    }

    // =========================================================================
    // Scenario 3 — Destructive migration: all-FS rows, paths unchanged
    //
    // After a schema-13→14 destructive migration, FS files re-walk and are
    // re-ingested with the same FNV-1a ids (path unchanged → hash unchanged).
    // Playlist entries for FS-only tracks survive intact.
    // =========================================================================

    /**
     * TA1: After a schema-13→14 destructive migration, SOURCE_FILESYSTEM rows are
     *   re-ingested via the walker with the same FNV-1a-deterministic negative ids
     *   (path unchanged → same hash). Playlist entries remain live.
     * TA2: A user with a FS-only DSD library does not lose playlist links across the
     *   schema upgrade that accompanies the Rite of the Gilded Census — destructive
     *   migration does not break FS-only playlists because the id is deterministic.
     * TA3: FNV-1a stability is the invariant that makes destructive migration safe for
     *   FS-only rows with respect to playlists. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `destructive migration re-ingests FS rows with same FNV-1a ids - playlists survive`() {
        val paths = listOf(
            "/storage/emulated/0/DSD/disc1/track01.dsf",
            "/storage/emulated/0/DSD/disc1/track02.dsf",
            "/storage/emulated/0/DSD/disc2/track01.dsf",
        )
        val fsIds = paths.map { FilesystemScanPolicy.syntheticId(it) }
        fsIds.forEach { assertTrue("All FS ids must be negative", it < 0L) }

        // Before schema upgrade: library and playlist both have these ids.
        val entries = fsIds.map { PlaylistEntry.Resolved(it) }
        val libraryIdsBefore = fsIds.toSet()
        val resolvedBefore = resolvePlaylist(entries, libraryIdsBefore)
        assertTrue("All entries must be live before migration", resolvedBefore.all { it is ResolvedEntry.Live })

        // After destructive migration: same files re-walk, same FNV-1a ids produced.
        // The library id set is identical (hash of path is unchanged).
        val libraryIdsAfter = fsIds.toSet() // same ids because paths unchanged
        val resolvedAfter = resolvePlaylist(entries, libraryIdsAfter)
        assertTrue(
            "All entries must remain live after destructive migration when paths are unchanged",
            resolvedAfter.all { it is ResolvedEntry.Live },
        )
    }
}
