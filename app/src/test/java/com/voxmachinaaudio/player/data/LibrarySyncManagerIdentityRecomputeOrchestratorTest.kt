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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Orchestrator integration test for [LibrarySyncManager.syncFilesystem]'s general
 * identity-recompute sweep ([LibrarySyncManager.recomputeAlbumIdentities]) — Rite of the
 * Sundered Pressing — Gate 2 (Logis P0 + Scrutator P1 gate-close finding).
 *
 * **Why this test exists (the untested seam):** every OTHER `syncFilesystem` test in this
 * suite stubs `identityRecomputeCandidates()` to `emptyList()` (either directly, via
 * [NoopSongDao], or via a hand-rolled `FakeSongDao` that never populates it) — so
 * `recomputeAlbumIdentities()`'s body (the `cohorts.groupBy` construction, the per-row
 * `resolveTrackDiscriminator` call, the
 * `newAlbumId != row.albumId` diff-guard, and the `batchUpdateAlbumIds` write) has NEVER
 * been exercised end-to-end through the real `syncFilesystem()` entry point. Only the pure
 * `resolveTrackDiscriminator` function (tested in isolation by
 * [LibrarySyncManagerIdentityRecomputeTest]) and the raw SQL query (tested against a real
 * DB by `IdentityRecomputeCandidatesRobolectricTest`) had coverage — the ORCHESTRATION
 * gluing them together did not.
 *
 * **What this drives:** [LibrarySyncManager.syncFilesystem] (already `internal`, already
 * called directly by sibling tests — see [LibrarySyncManagerOpenObscuraBackfillTest] for
 * the precedent null-context pattern) against a fake [SongDao] whose
 * `identityRecomputeCandidates()` returns a NON-EMPTY, 100%-enriched, TWO-cohort candidate
 * set — one cohort with a genuine two-value MEDIA split (distinct editions), one cohort
 * with no cascade tags at all (stays on the pre-rite 2-field key, per the year-rung
 * removal). Asserts the captured `batchUpdateAlbumIds` argument shows the correct
 * per-song `albumId` split.
 *
 * **Rite of the Absent Witness — Gate 1 (2026-07-06):** the cohort-wide unique-value
 * blank-fill (I3) this suite's `P1 case-blind fill` test relied on is STRUCK. Fill-dependent
 * assertions below are re-pointed to the new fracture outcome — a blank track no
 * longer merges with its siblings even when they unanimously agree.
 *
 * Rite of the Sundered Pressing — Gate 2 (base orchestration); Rite of the Absent Witness —
 * Gate 1 (fracture re-assertion).
 */
class LibrarySyncManagerIdentityRecomputeOrchestratorTest {

    // ── Fake DAO — captures batchUpdateAlbumIds, serves a real candidate set ──────

    private class OrchestratorFakeSongDao(
        private val candidates: List<SongDao.IdentityRecomputeCandidate>,
    ) : NoopSongDao() {
        /** Every call to [batchUpdateAlbumIds], in invocation order. */
        val batchUpdateAlbumIdsCalls = mutableListOf<Map<Long, Long>>()

        override suspend fun identityRecomputeCandidates(): List<SongDao.IdentityRecomputeCandidate> =
            candidates

        override suspend fun batchUpdateAlbumIds(updates: Map<Long, Long>) {
            batchUpdateAlbumIdsCalls += updates
        }

        // getSourceFilesystemRowsWithZeroAlbumId (the 0L-backfill, a SIBLING pass that
        // also runs inside syncFilesystem before the identity-recompute sweep) stays at
        // NoopSongDao's default emptyList() — isolating this test to the identity-
        // recompute seam specifically.
    }

    private fun skipSentinelStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("orchestrator_test_upgrade", ".preferences_pb")
        f.deleteOnExit()
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun buildManager(dao: OrchestratorFakeSongDao): LibrarySyncManager = LibrarySyncManager(
        ctx = null,
        songDao = dao,
        upgradeStateStore = skipSentinelStore(),
    )

    /** Fixture builder mirroring [LibrarySyncManagerIdentityRecomputeTest]'s `row` helper. */
    private fun candidate(
        id: Long,
        album: String,
        artist: String,
        albumArtist: String? = artist,
        albumMbid: String? = null,
        albumMedia: String? = null,
        currentAlbumId: Long,
    ) = SongDao.IdentityRecomputeCandidate(
        id = id,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
        album = album,
        artist = artist,
        albumArtist = albumArtist,
        albumId = currentAlbumId,
        albumMbid = albumMbid,
        albumBarcode = null,
        albumMedia = albumMedia,
        albumVersion = null,
        albumCatalogNumber = null,
    )

    @Test
    fun `syncFilesystem drives a genuine edition split through to batchUpdateAlbumIds`() = runTest {
        val album = "Bocanada"
        val artist = "Gustavo Cerati"
        // Pre-recompute: all four rows currently collapsed onto ONE albumId (the pre-rite
        // 2-field baseline — exactly what a pre-Gate-2 library would show).
        val collapsedAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, artist)

        val vinylRows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMedia = "Vinyl", currentAlbumId = collapsedAlbumId),
            candidate(id = 2L, album = album, artist = artist, albumMedia = "Vinyl", currentAlbumId = collapsedAlbumId),
        )
        val cdRows = listOf(
            candidate(id = 3L, album = album, artist = artist, albumMedia = "CD", currentAlbumId = collapsedAlbumId),
            candidate(id = 4L, album = album, artist = artist, albumMedia = "CD", currentAlbumId = collapsedAlbumId),
        )

        val dao = OrchestratorFakeSongDao(candidates = vinylRows + cdRows)
        val manager = buildManager(dao)

        manager.syncFilesystem()

        assertTrue(
            "batchUpdateAlbumIds must have been called — a genuine edition split was fed in",
            dao.batchUpdateAlbumIdsCalls.isNotEmpty(),
        )
        // Merge all captured calls (production code calls it once per non-empty updates map,
        // but merge defensively in case a future refactor batches differently).
        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }

        assertEquals("All four rows must receive a new albumId", setOf(1L, 2L, 3L, 4L), allUpdates.keys)

        val vinylAlbumId1 = allUpdates.getValue(1L)
        val vinylAlbumId2 = allUpdates.getValue(2L)
        val cdAlbumId3 = allUpdates.getValue(3L)
        val cdAlbumId4 = allUpdates.getValue(4L)

        assertEquals("Both Vinyl rows must land on the SAME new albumId", vinylAlbumId1, vinylAlbumId2)
        assertEquals("Both CD rows must land on the SAME new albumId", cdAlbumId3, cdAlbumId4)
        assertNotEquals(
            "Vinyl and CD rows must land on DIFFERENT albumIds — the genuine edition split",
            vinylAlbumId1,
            cdAlbumId3,
        )
        assertNotEquals(
            "The new Vinyl albumId must differ from the pre-recompute collapsed albumId " +
                "(the whole point of the split — it must actually move)",
            collapsedAlbumId,
            vinylAlbumId1,
        )
        assertNotEquals(
            "The new CD albumId must differ from the pre-recompute collapsed albumId",
            collapsedAlbumId,
            cdAlbumId3,
        )

        // Cross-check against the pure function directly — the orchestrator's output must
        // match what FilesystemScanPolicy.syntheticAlbumId computes for each discriminator.
        assertEquals(FilesystemScanPolicy.syntheticAlbumId(album, artist, "Vinyl"), vinylAlbumId1)
        assertEquals(FilesystemScanPolicy.syntheticAlbumId(album, artist, "CD"), cdAlbumId3)
    }

    @Test
    fun `syncFilesystem diff guard skips rows whose recomputed albumId is unchanged`() = runTest {
        // A cohort with NO cascade tags: resolveTrackDiscriminator resolves null for
        // every row (year rung removed), so the recomputed albumId is byte-identical to
        // the ALREADY-STORED 2-field-key albumId. The newAlbumId != row.albumId diff-guard
        // must prevent these rows from appearing in the batchUpdateAlbumIds call at all.
        val album = "Kind of Blue"
        val artist = "Miles Davis"
        val stableAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, artist)

        val rows = listOf(
            candidate(id = 10L, album = album, artist = artist, albumMedia = null, currentAlbumId = stableAlbumId),
            candidate(id = 11L, album = album, artist = artist, albumMedia = null, currentAlbumId = stableAlbumId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        val manager = buildManager(dao)

        manager.syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertTrue(
            "Rows whose recomputed albumId is unchanged from the stored value must NOT " +
                "appear in any batchUpdateAlbumIds call (the newAlbumId != row.albumId " +
                "diff-guard) — got: $allUpdates",
            allUpdates.isEmpty(),
        )
    }

    @Test
    fun `syncFilesystem handles two independent cohorts one splitting one stable in the same sweep`() = runTest {
        // Cohort A: a genuine two-value split (must produce updates).
        // Cohort B: no cascade tags, already at the stable 2-field albumId (must NOT
        // produce updates for its rows) — proves the diff-guard operates per-row across
        // a mixed-shape candidate set, not merely in isolation.
        val albumA = "Bocanada"
        val artistA = "Gustavo Cerati"
        val collapsedA = FilesystemScanPolicy.syntheticAlbumId(albumA, artistA)

        val albumB = "Kind of Blue"
        val artistB = "Miles Davis"
        val stableB = FilesystemScanPolicy.syntheticAlbumId(albumB, artistB)

        val cohortA = listOf(
            candidate(id = 1L, album = albumA, artist = artistA, albumMedia = "Vinyl", currentAlbumId = collapsedA),
            candidate(id = 2L, album = albumA, artist = artistA, albumMedia = "CD", currentAlbumId = collapsedA),
        )
        val cohortB = listOf(
            candidate(id = 20L, album = albumB, artist = artistB, albumMedia = null, currentAlbumId = stableB),
            candidate(id = 21L, album = albumB, artist = artistB, albumMedia = null, currentAlbumId = stableB),
        )

        val dao = OrchestratorFakeSongDao(candidates = cohortA + cohortB)
        val manager = buildManager(dao)

        manager.syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals(
            "Only cohort A's two rows must appear in the update set — cohort B is stable",
            setOf(1L, 2L),
            allUpdates.keys,
        )
        assertNotEquals(allUpdates.getValue(1L), allUpdates.getValue(2L))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Reunified Annal — P1 normalization asymmetry. The Kotlin cohort
    // key (recomputeAlbumIdentities' private groupBy) must fold to the SAME case-
    // blind, whitespace-trimmed equivalence classes FilesystemScanPolicy.
    // syntheticAlbumId hashes — so a case/whitespace-variant cohort resolves in ONE
    // cohort (one albumId) and does NOT spuriously split post-update.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `P1 case-variant album resolves in ONE cohort - Greatest Hits and GREATEST HITS do not split`() = runTest {
        // The project's own Cased Cohort rite proves "Greatest Hits" / "GREATEST HITS" share
        // one synthetic albumId (the hash lowercases each component). Pre-P1 the recompute
        // groupBy was raw-cased, so these two rows fractured into TWO cohorts and could land
        // on two different albumIds — the spurious SPLIT this rite cures. With the fold they
        // must resolve as ONE cohort.
        val artist = "Queen"
        // The current (pre-recompute) stored albumId is the case-blind hash value — the same
        // for both rows regardless of stored tag case (that is the whole point).
        val storedAlbumId = FilesystemScanPolicy.syntheticAlbumId("Greatest Hits", artist)

        val rows = listOf(
            candidate(id = 1L, album = "Greatest Hits", artist = artist, albumMedia = null, currentAlbumId = storedAlbumId),
            candidate(id = 2L, album = "GREATEST HITS", artist = artist, albumMedia = null, currentAlbumId = storedAlbumId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        val manager = buildManager(dao)

        manager.syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        // I1: both rows already sit at the correct case-blind hash → the diff-guard skips
        // them entirely. No split, no churn.
        assertTrue(
            "A consistent case-variant cohort at the correct case-blind albumId must produce " +
                "ZERO updates (no split, no churn) — got: $allUpdates",
            allUpdates.isEmpty(),
        )
    }

    @Test
    fun `P1 case-variant cohort with a discriminator lands both rows on the SAME albumId`() = runTest {
        // Same case-variant cohort, but now carrying a discriminator (MEDIA). Both rows must
        // fold into one cohort AND resolve the single MEDIA value cohort-wide, landing on ONE
        // shared albumId — never two. Here the stored ids are stale (0L-ish) so the recompute
        // actually writes, letting us assert the two rows converge.
        val artist = "Queen"
        val staleId = -999_999L
        val rows = listOf(
            candidate(id = 1L, album = "Greatest Hits", artist = artist, albumMedia = "Vinyl", currentAlbumId = staleId),
            candidate(id = 2L, album = "GREATEST HITS", artist = artist, albumMedia = "Vinyl", currentAlbumId = staleId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        val manager = buildManager(dao)

        manager.syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals("Both case-variant rows must be re-keyed", setOf(1L, 2L), allUpdates.keys)
        assertEquals(
            "Case-variant rows must converge on ONE albumId — the fold merged them into a " +
                "single cohort with a single resolved discriminator",
            allUpdates.getValue(1L),
            allUpdates.getValue(2L),
        )
        // And that shared id equals the canonical 3-arg hash — proving the merge landed on
        // the hash's own equivalence class, not some accidental value.
        assertEquals(
            FilesystemScanPolicy.syntheticAlbumId("Greatest Hits", artist, "Vinyl"),
            allUpdates.getValue(1L),
        )
    }

    @Test
    fun `silent_colophon case-variant MEDIA converges and the blank third row now SUBSUMES too`() = runTest {
        // Rite of the Absent Witness — Gate 1 originally struck the cohort-wide unique-value
        // fill and made this a fracture (the blank row landed on its OWN null-discriminator
        // id, different from the two tagged rows). Rite of the Silent Colophon (2026-07-12)
        // amends that: "Vinyl"/"vinyl" fold to ONE distinct discriminator (case-insensitive,
        // INV5), so the cohort has exactly one distinct non-null value and the blank row now
        // SUBSUMES onto it (null ⊑ d) rather than fracturing off. All three converge.
        val album = "Innuendo"
        val artist = "Queen"
        val staleId = -888_888L
        val rows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMedia = "Vinyl", currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, albumMedia = "vinyl", currentAlbumId = staleId),
            candidate(id = 3L, album = album, artist = artist, albumMedia = null, currentAlbumId = staleId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        val manager = buildManager(dao)

        manager.syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals("All three rows re-keyed off the stale id", setOf(1L, 2L, 3L), allUpdates.keys)
        assertEquals(
            "The two case-variant tagged rows converge on ONE albumId (the hash still folds " +
                "case)",
            allUpdates.getValue(1L),
            allUpdates.getValue(2L),
        )
        assertEquals(
            "The blank third row now SUBSUMES onto the single distinct discriminator " +
                "(Silent Colophon) instead of fracturing off onto the null path",
            allUpdates.getValue(1L),
            allUpdates.getValue(3L),
        )
        assertEquals(
            "All three land on the canonical 3-arg hash for the single ('vinyl') discriminator",
            FilesystemScanPolicy.syntheticAlbumId(album, artist, "Vinyl"),
            allUpdates.getValue(3L),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Silent Colophon (2026-07-12) — cohort-level absence subsumption.
    // A bare (no-discriminator) row is compatible with its cohort's SINGLE distinct
    // non-null discriminator (null ⊑ d); two-or-more distinct values still conflict and
    // bare rows fall back to the null path, fail-closed. INV1-INV6 per the campaign doc.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INV1 - all-null-discriminator cohort keys byte-identical to the 2-arg hash`() = runTest {
        // Subsumed is null when there are zero distinct non-null discriminators — every row
        // must fall through to the pre-rite 2-field key exactly as before this amendment.
        val album = "Kind of Blue"
        val artist = "Miles Davis"
        val staleId = -111_111L
        val rows = listOf(
            candidate(id = 1L, album = album, artist = artist, currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, currentAlbumId = staleId),
            candidate(id = 3L, album = album, artist = artist, currentAlbumId = staleId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        buildManager(dao).syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals(setOf(1L, 2L, 3L), allUpdates.keys)
        val expected = FilesystemScanPolicy.syntheticAlbumId(album, artist)
        assertEquals(expected, allUpdates.getValue(1L))
        assertEquals(expected, allUpdates.getValue(2L))
        assertEquals(expected, allUpdates.getValue(3L))
    }

    @Test
    fun `INV2 - one tagged row and one bare row both re-key onto the 3-arg hash of the tag`() = runTest {
        val album = "Comfort in Chaos"
        val artist = "John Summit"
        val staleId = -222_222L
        val rows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "X", currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, currentAlbumId = staleId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        buildManager(dao).syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals(setOf(1L, 2L), allUpdates.keys)
        val expected = FilesystemScanPolicy.syntheticAlbumId(album, artist, "X")
        assertEquals(
            "The bare row must subsume onto the tagged row's discriminator and both must " +
                "land on the same id, equal to the canonical 3-arg hash",
            expected,
            allUpdates.getValue(1L),
        )
        assertEquals(
            "The bare row must land on the SAME id as the tagged row",
            allUpdates.getValue(1L),
            allUpdates.getValue(2L),
        )
    }

    @Test
    fun `INV3 - two distinct tagged discriminators leave the bare row on the null path fail-closed`() = runTest {
        val album = "Clarity"
        val artist = "ZEDD"
        val staleId = -333_333L
        val rows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "X", currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, albumMbid = "Y", currentAlbumId = staleId),
            candidate(id = 3L, album = album, artist = artist, currentAlbumId = staleId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        buildManager(dao).syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals(setOf(1L, 2L, 3L), allUpdates.keys)
        val idX = FilesystemScanPolicy.syntheticAlbumId(album, artist, "X")
        val idY = FilesystemScanPolicy.syntheticAlbumId(album, artist, "Y")
        val idBare = FilesystemScanPolicy.syntheticAlbumId(album, artist)
        assertEquals("X-row keys the 3-arg hash of X", idX, allUpdates.getValue(1L))
        assertEquals("Y-row keys the 3-arg hash of Y", idY, allUpdates.getValue(2L))
        assertEquals(
            "Bare row falls back to the plain 2-arg (null) path — fail-closed, joins NEITHER " +
                "edition",
            idBare,
            allUpdates.getValue(3L),
        )
        assertTrue(
            "All three ids must be pairwise distinct — no guessing which edition the bare " +
                "row belongs to",
            setOf(idX, idY, idBare).size == 3,
        )
    }

    @Test
    fun `INV5 - case-variant discriminators normalize to ONE distinct value and the bare row subsumes`() = runTest {
        val album = "Secrets"
        val artist = "Tudor"
        val staleId = -555_555L
        val rows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "abc-DEF", currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, albumMbid = "ABC-def", currentAlbumId = staleId),
            candidate(id = 3L, album = album, artist = artist, currentAlbumId = staleId),
        )

        val dao = OrchestratorFakeSongDao(candidates = rows)
        buildManager(dao).syncFilesystem()

        val allUpdates = dao.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertEquals(setOf(1L, 2L, 3L), allUpdates.keys)
        assertEquals(
            "\"abc-DEF\" and \"ABC-def\" case-fold to ONE distinct discriminator — all three " +
                "rows must share one albumId",
            allUpdates.getValue(1L),
            allUpdates.getValue(2L),
        )
        assertEquals(
            allUpdates.getValue(1L),
            allUpdates.getValue(3L),
        )
    }

    @Test
    fun `INV6 - a bare row deterministically reverts to the null path once a second edition arrives`() = runTest {
        val album = "I Want You To Stay"
        val artist = "Alex Hook"
        val staleId = -666_666L

        // Sweep 1 — INV2 shape: one tagged row + one bare row, merged onto the tagged id.
        val mergedRows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "X", currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, currentAlbumId = staleId),
        )
        val dao1 = OrchestratorFakeSongDao(candidates = mergedRows)
        buildManager(dao1).syncFilesystem()
        val mergedUpdates = dao1.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        val mergedId = FilesystemScanPolicy.syntheticAlbumId(album, artist, "X")
        assertEquals(mergedId, mergedUpdates.getValue(1L))
        assertEquals(
            "Precondition: sweep 1 merges the bare row onto the tagged discriminator",
            mergedId,
            mergedUpdates.getValue(2L),
        )

        // Sweep 2 — a genuinely different edition (mbid "Y") arrives. The candidate set now
        // reflects the bare row already sitting at mergedId (as sweep 1 left it) plus the
        // new edition row — a fresh, second, independent run of the sweep against the
        // widened cohort (derive-don't-latch: recomputed from scratch, no state carried).
        val widenedRows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "X", currentAlbumId = mergedId),
            candidate(id = 2L, album = album, artist = artist, currentAlbumId = mergedId),
            candidate(id = 3L, album = album, artist = artist, albumMbid = "Y", currentAlbumId = mergedId),
        )
        val dao2 = OrchestratorFakeSongDao(candidates = widenedRows)
        buildManager(dao2).syncFilesystem()
        val widenedUpdates = dao2.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }

        val idX = FilesystemScanPolicy.syntheticAlbumId(album, artist, "X")
        val idY = FilesystemScanPolicy.syntheticAlbumId(album, artist, "Y")
        val idBare = FilesystemScanPolicy.syntheticAlbumId(album, artist)
        assertTrue(
            "Row 1 (mbid X) already sits at X's id (seeded currentAlbumId = mergedId = idX) — " +
                "unchanged by the widened cohort, so the diff-guard skips it entirely",
            1L !in widenedUpdates,
        )
        assertEquals(
            "The bare row must DETERMINISTICALLY REVERT to the null path now that the " +
                "cohort has two distinct discriminators — no longer safe to attribute",
            idBare,
            widenedUpdates.getValue(2L),
        )
        assertEquals("The new edition row (mbid Y) keys its own 3-arg hash", idY, widenedUpdates.getValue(3L))
    }

    @Test
    fun `INV4 - re-running the sweep against an unchanged INV2 cohort is idempotent`() = runTest {
        // One tagged row (mbid "X") + one bare row — sweep 1 must subsume the bare row onto
        // X's id (INV2 shape). Sweep 2 runs against the SAME cohort with the rows now sitting
        // at their post-sweep-1 albumId; since `subsumed` is a pure function of the cohort's
        // rows (INV4) the recomputed id is byte-identical, so the diff-guard must produce
        // NO further writes — idempotence, not merely convergence.
        val album = "A Town Called Paradise"
        val artist = "Tiësto"
        val staleId = -444_444L

        val rows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "X", currentAlbumId = staleId),
            candidate(id = 2L, album = album, artist = artist, currentAlbumId = staleId),
        )
        val dao1 = OrchestratorFakeSongDao(candidates = rows)
        buildManager(dao1).syncFilesystem()
        val sweep1Updates = dao1.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        val mergedId = FilesystemScanPolicy.syntheticAlbumId(album, artist, "X")
        assertEquals("Sweep 1: tagged row converges to the 3-arg hash", mergedId, sweep1Updates.getValue(1L))
        assertEquals(
            "Sweep 1: bare row subsumes onto the same id",
            mergedId,
            sweep1Updates.getValue(2L),
        )

        // Sweep 2 — same cohort, rows now seeded at sweep 1's converged id.
        val settledRows = listOf(
            candidate(id = 1L, album = album, artist = artist, albumMbid = "X", currentAlbumId = mergedId),
            candidate(id = 2L, album = album, artist = artist, currentAlbumId = mergedId),
        )
        val dao2 = OrchestratorFakeSongDao(candidates = settledRows)
        buildManager(dao2).syncFilesystem()
        val sweep2Updates = dao2.batchUpdateAlbumIdsCalls.fold(mutableMapOf<Long, Long>()) { acc, m ->
            acc.putAll(m); acc
        }
        assertTrue(
            "Sweep 2 against an unchanged cohort must write NOTHING — the diff-guard sees " +
                "no divergence between the recomputed id and the already-settled id — got: " +
                "$sweep2Updates",
            sweep2Updates.isEmpty(),
        )
    }
}
