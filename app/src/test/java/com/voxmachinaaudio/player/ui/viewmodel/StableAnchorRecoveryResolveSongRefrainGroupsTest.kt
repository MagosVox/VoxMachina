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

import com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCandidateRow
import com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCountRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sanctum Stable-Anchor Recovery — Gate 1 resolver-logic proofs.
 *
 * Drives the extracted top-level function [resolveSongRefrainGroups] — the load-bearing
 * AMBIGUITY-SEMANTICS core of the song-axis Refrain (the single load-bearing spec of this
 * gate per the campaign doc):
 *  - **Drop on >1 matching `logical_song`** (listener-split cohort) — never re-merge.
 *  - **Recency pick, not string/numeric MAX**, when a matched group has multiple current
 *    members or when a group holds mixed pre-/post-retag fingerprints.
 *  - **Merge-before-limit** across distinct fingerprint values that resolve to the same
 *    current songId (a retag changes the stamped fingerprint text over time).
 *
 * The DB-bound wiring (DAO batched-join queries → this resolver → live-join render) is
 * proved on Robolectric across four scenario-scoped tests:
 * `StableAnchorRecoveryHappyPathWiringTest`, `StableAnchorRecoveryDropOnSplitWiringTest`,
 * `StableAnchorRecoveryPostRestoreTriggerWiringTest`, and
 * `StableAnchorRecoveryArchiveRestoreWiringTest`.
 */
class StableAnchorRecoveryResolveSongRefrainGroupsTest {

    private fun group(fingerprint: String, plays: Int) =
        SongFingerprintCountRow(fingerprint = fingerprint, plays = plays)

    private fun candidate(fingerprint: String, songId: Long, matchCount: Int, recencyTs: Long) =
        SongFingerprintCandidateRow(
            fingerprint = fingerprint,
            songId = songId,
            matchCount = matchCount,
            recencyTs = recencyTs,
        )

    // ── Happy path ──

    /** One stamped fingerprint → one logical_song → one member → current songId. Emits. */
    @Test
    fun happyPath_singleFingerprintSingleMember_resolves() {
        val fp = "echoes|pink floyd|1411200"
        val groups = listOf(group(fp, plays = 5))
        val candidates = listOf(candidate(fp, songId = 42L, matchCount = 1, recencyTs = 1000L))

        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 5)

        assertEquals(1, resolved.size)
        assertEquals(42L, resolved[0].effectiveId)
        assertEquals(5, resolved[0].plays)
    }

    // ── Load-bearing: drop on split ──

    /**
     * Fingerprint matches TWO logical_song rows (listener-split cohort): DROPS. Never
     * re-merged. This is the single load-bearing assertion of the gate — negative-control
     * verified by the Fabricator (reverting the `matchCount != 1` guard to accept ANY
     * matchCount makes this test fail; restoring the guard makes it pass again).
     */
    @Test
    fun ambiguousFingerprint_matchesTwoLogicalSongs_drops() {
        val fp = "same title|same artist|30000"
        val groups = listOf(group(fp, plays = 10))
        // Both candidate rows report matchCount = 2 — the fingerprint matches two DISTINCT
        // logical_song rows (the listener split them via SongSplitOverrideEntity).
        val candidates = listOf(
            candidate(fp, songId = 1L, matchCount = 2, recencyTs = 500L),
            candidate(fp, songId = 2L, matchCount = 2, recencyTs = 900L),
        )

        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 5)

        assertTrue(
            "Ambiguous fingerprint (matchCount=2) must be DROPPED entirely, never resolved " +
                "to either candidate songId — re-merging a listener split is a doctrinal " +
                "violation (never guess).",
            resolved.isEmpty(),
        )
    }

    /** No candidates at all for a stamped fingerprint (deleted/unscanned song) also drops. */
    @Test
    fun fingerprintWithNoCandidates_drops() {
        val fp = "orphaned|nobody|60000"
        val groups = listOf(group(fp, plays = 4))
        val resolved = resolveSongRefrainGroups(groups, emptyList(), floor = 3, topN = 5)
        assertTrue(resolved.isEmpty())
    }

    // ── Aggregate at the logical-song level (multiple current members) ──

    /**
     * Fingerprint matches ONE logical_song with MULTIPLE current members (duplicate
     * physical files sharing a fingerprint): aggregates at the logical-song level — the
     * recency-winning member's songId represents the group, and the group's FULL play
     * count carries onto it (not split across members).
     */
    @Test
    fun oneLogicalSongMultipleMembers_aggregatesAtLogicalSongLevel() {
        val fp = "duplicate track|artist|180000"
        val groups = listOf(group(fp, plays = 8))
        val candidates = listOf(
            candidate(fp, songId = 10L, matchCount = 1, recencyTs = 1_000L),
            candidate(fp, songId = 11L, matchCount = 1, recencyTs = 5_000L), // most recent
        )

        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 5)

        assertEquals(1, resolved.size)
        assertEquals(
            "Recency-winning member (higher recencyTs) represents the aggregated group",
            11L,
            resolved[0].effectiveId,
        )
        assertEquals(
            "Full group play count carries onto the representative songId",
            8,
            resolved[0].plays,
        )
    }

    // ── Load-bearing: recency pick, not string/numeric MAX ──

    /**
     * Group holds MIXED members where the LOWER songId is more recent: recency-MAX picks
     * the more recent one (songId 5), NOT the numerically-larger songId (99) a naive
     * MAX(songId) heuristic would pick. This is the Frankenstein-MAX counterexample the
     * campaign doc calls out — `songId` is not a function of the fingerprint, so a
     * non-recency tiebreak can pick a member that no longer reflects the most recently
     * observed mapping.
     */
    @Test
    fun mixedMembers_recencyPicksCorrectlyOverNumericMax() {
        val fp = "retagged song|artist x|210000"
        val groups = listOf(group(fp, plays = 6))
        val candidates = listOf(
            // Numerically LARGER songId, but STALE (older recencyTs) — a naive
            // MAX(songId) or string-MAX heuristic would wrongly pick this one.
            candidate(fp, songId = 99L, matchCount = 1, recencyTs = 100L),
            // Numerically SMALLER songId, but the MOST RECENTLY observed member.
            candidate(fp, songId = 5L, matchCount = 1, recencyTs = 9_999L),
        )

        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 5)

        assertEquals(1, resolved.size)
        assertEquals(
            "Recency (MAX startTs) must pick songId=5 (most recently observed), NOT " +
                "songId=99 (numerically larger but stale) — a MAX(songId) revert would " +
                "make this assertion fail.",
            5L,
            resolved[0].effectiveId,
        )
    }

    // ── Merge-before-limit across a retag boundary ──

    /**
     * Merge-before-limit: OLD fingerprint (pre-retag) and NEW fingerprint (post-retag) for
     * the SAME physical song are two separate `groups` entries, each independently
     * resolving to the SAME current songId. Their play counts must SUM before the
     * floor/sort/take-N cut — a split pair both individually below a tight top-N=1 cut
     * merges and ranks in, mirroring the album axis's merge-before-limit proof.
     */
    @Test
    fun mergeBeforeLimit_retaggedFingerprintPairMergesAndRanksIn() {
        val oldFp = "old title|artist|180000"
        val newFp = "new title|artist|180000"
        val unrelatedFp = "unrelated|artist|180000"
        val groups = listOf(
            group(oldFp, plays = 3),
            group(newFp, plays = 4),
            group(unrelatedFp, plays = 5), // bigger individually, but loses once oldFp+newFp merge
        )
        val candidates = listOf(
            candidate(oldFp, songId = 7L, matchCount = 1, recencyTs = 1_000L),
            candidate(newFp, songId = 7L, matchCount = 1, recencyTs = 2_000L),
            candidate(unrelatedFp, songId = 8L, matchCount = 1, recencyTs = 1_500L),
        )

        // topN = 1 would cut the 3-play and 4-play groups individually; merged (7) beats 5.
        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 1)

        assertEquals(1, resolved.size)
        assertEquals(7L, resolved[0].effectiveId)
        assertEquals(7, resolved[0].plays)
    }

    // ── Floor ──

    @Test
    fun floor_dropsBelowThreshold() {
        val fp = "small|artist|60000"
        val groups = listOf(group(fp, plays = 2))
        val candidates = listOf(candidate(fp, songId = 1L, matchCount = 1, recencyTs = 1L))
        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 5)
        assertTrue(resolved.isEmpty())
    }

    // ── Ordering ──

    @Test
    fun sortedByPlaysDescending() {
        val fpA = "a|artist|60000"
        val fpB = "b|artist|60000"
        val groups = listOf(group(fpA, plays = 4), group(fpB, plays = 9))
        val candidates = listOf(
            candidate(fpA, songId = 1L, matchCount = 1, recencyTs = 1L),
            candidate(fpB, songId = 2L, matchCount = 1, recencyTs = 1L),
        )
        val resolved = resolveSongRefrainGroups(groups, candidates, floor = 3, topN = 5)
        assertEquals(listOf(2L, 1L), resolved.map { it.effectiveId })
    }
}
