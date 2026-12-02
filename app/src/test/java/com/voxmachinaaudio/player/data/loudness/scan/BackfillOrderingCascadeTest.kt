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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.db.BackfillCandidateRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Side-effect-free tier-cascade + merge/dedup tests for
 * [BackfillOrderingCascade] — Rite of the Unbidden Level, Gate 3. `memory/
 * proposed/campaign_rite_of_the_unbidden_level.md` §6.2, §13 G3, §16
 * cold-cascade order coverage.
 *
 * No Room, no coroutines — [BackfillOrderingCascade.order] is a
 * side-effect-free function of its inputs.
 */
class BackfillOrderingCascadeTest {

    private fun candidate(
        id: Long,
        durationMs: Long = 200_000L,
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        albumId: Long = 1L,
        artist: String = "Artist",
        canonicalLocation: String = "loc/$id",
        mimeType: String? = "audio/flac",
        compressionType: String? = null,
    ) = BackfillCandidateRow(id, durationMs, bitDepth, sampleRate, albumId, artist, canonicalLocation, mimeType, compressionType)

    // =========================================================================
    // Tier 1 — played-neighborhood promotion
    // =========================================================================

    @Test
    fun `album sibling is promoted to tier 1`() {
        val candidates = listOf(candidate(id = 1L), candidate(id = 2L), candidate(id = 3L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(
                albumSiblingSongIds = listOf(2L),
            ),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(2L, result.first().songId)
        assertEquals(BackfillOrderingCascade.Tier.PLAYED_NEIGHBORHOOD, result.first().tier)
    }

    @Test
    fun `neighborhood insertion order is album then artist then folder`() {
        val candidates = listOf(candidate(id = 1L), candidate(id = 2L), candidate(id = 3L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(
                albumSiblingSongIds = listOf(3L),
                artistSiblingSongIds = listOf(1L),
                folderSiblingSongIds = listOf(2L),
            ),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(3L, 1L, 2L), result.map { it.songId })
    }

    @Test
    fun `a candidate appearing in multiple neighborhood arms is emitted once, at its first occurrence`() {
        val candidates = listOf(candidate(id = 1L), candidate(id = 2L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(
                albumSiblingSongIds = listOf(1L),
                artistSiblingSongIds = listOf(1L, 2L),
            ),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(1L, 2L), result.map { it.songId })
        assertEquals(1, result.count { it.songId == 1L })
    }

    @Test
    fun `a neighborhood songId not in the candidate set is ignored`() {
        val candidates = listOf(candidate(id = 1L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(
                albumSiblingSongIds = listOf(999L), // already measured / not a candidate
            ),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(1L), result.map { it.songId })
        assertEquals(BackfillOrderingCascade.Tier.CHEAPEST_FIRST, result.first().tier)
    }

    // =========================================================================
    // Tier 2 — Sanctum hot-set
    // =========================================================================

    @Test
    fun `sanctum hot-set order is preserved verbatim`() {
        val candidates = listOf(candidate(id = 1L), candidate(id = 2L), candidate(id = 3L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(orderedSongIds = listOf(3L, 1L)),
        )

        assertEquals(listOf(3L, 1L, 2L), result.map { it.songId })
        assertEquals(BackfillOrderingCascade.Tier.SANCTUM_HOT_SET, result[0].tier)
        assertEquals(BackfillOrderingCascade.Tier.SANCTUM_HOT_SET, result[1].tier)
        assertEquals(BackfillOrderingCascade.Tier.CHEAPEST_FIRST, result[2].tier)
    }

    @Test
    fun `tier 1 wins over tier 2 for the same songId (cross-tier dedup)`() {
        val candidates = listOf(candidate(id = 1L), candidate(id = 2L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(albumSiblingSongIds = listOf(1L)),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(orderedSongIds = listOf(1L, 2L)),
        )

        assertEquals(1, result.count { it.songId == 1L })
        assertEquals(BackfillOrderingCascade.Tier.PLAYED_NEIGHBORHOOD, result.first { it.songId == 1L }.tier)
        assertEquals(BackfillOrderingCascade.Tier.SANCTUM_HOT_SET, result.first { it.songId == 2L }.tier)
    }

    @Test
    fun `empty sanctum hot-set is inert — fresh install falls through entirely to tier 3`() {
        val candidates = listOf(candidate(id = 1L, durationMs = 100_000L), candidate(id = 2L, durationMs = 50_000L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(2, result.size)
        assertEquals(setOf(BackfillOrderingCascade.Tier.CHEAPEST_FIRST), result.map { it.tier }.toSet())
    }

    // =========================================================================
    // Tier 3 — cheapest-first residual
    // =========================================================================

    @Test
    fun `cheapest-first orders ascending by estimated cost`() {
        val expensive = candidate(id = 1L, durationMs = 300_000L, bitDepth = 24, sampleRate = 192_000)
        val cheap = candidate(id = 2L, durationMs = 300_000L, bitDepth = 16, sampleRate = 44_100)
        val result = BackfillOrderingCascade.order(
            candidates = listOf(expensive, cheap),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(2L, 1L), result.map { it.songId })
    }

    @Test
    fun `cheapest-first ties break by songId ascending`() {
        val a = candidate(id = 5L, durationMs = 100_000L)
        val b = candidate(id = 2L, durationMs = 100_000L)
        val result = BackfillOrderingCascade.order(
            candidates = listOf(a, b),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(2L, 5L), result.map { it.songId })
    }

    @Test
    fun `null bitDepth or sampleRate falls back to 1x multiplier (cheapest tier)`() {
        val nullDiscriminators = candidate(id = 1L, durationMs = 300_000L, bitDepth = null, sampleRate = null)
        val hiRes = candidate(id = 2L, durationMs = 300_000L, bitDepth = 24, sampleRate = 96_000)
        val result = BackfillOrderingCascade.order(
            candidates = listOf(hiRes, nullDiscriminators),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        // The null-discriminator candidate must sort ahead of (or with) the
        // hi-res candidate — never penalized as if it were expensive.
        assertEquals(1L, result.first().songId)
    }

    @Test
    fun `every candidate appears exactly once across all tiers`() {
        val candidates = (1L..10L).map { candidate(id = it) }
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(albumSiblingSongIds = listOf(3L, 7L)),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(orderedSongIds = listOf(5L, 9L)),
        )

        assertEquals(10, result.size)
        assertEquals((1L..10L).toSet(), result.map { it.songId }.toSet())
    }

    @Test
    fun `custom cost multiplier is honored`() {
        val a = candidate(id = 1L)
        val b = candidate(id = 2L)
        val result = BackfillOrderingCascade.order(
            candidates = listOf(a, b),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
            costMultiplier = { if (it.id == 2L) 0L else 100L },
        )

        assertEquals(listOf(2L, 1L), result.map { it.songId })
    }

    @Test
    fun `defaultEstimatedCostMs is a side-effect-free function of duration and format`() {
        val baseline = candidate(id = 1L, durationMs = 44_100L, bitDepth = 16, sampleRate = 44_100)
        val doubleSampleRate = candidate(id = 2L, durationMs = 44_100L, bitDepth = 16, sampleRate = 88_200)

        val baselineCost = BackfillOrderingCascade.defaultEstimatedCostMs(baseline)
        val doubledCost = BackfillOrderingCascade.defaultEstimatedCostMs(doubleSampleRate)

        assertEquals(44_100L, baselineCost)
        assertEquals(88_200L, doubledCost)
    }

    // =========================================================================
    // Tier 4 — DSD_LAST (Rite of the Unbidden Level, Gate 4, Warmaster fixup
    // order). Covers BOTH DSD cohorts — mime-keyed and WavPack-DSD
    // compressionType-keyed — per the fixup order's explicit "the tier's own
    // cohort test must cover both mime-keyed and WVDSD rows" instruction.
    // =========================================================================

    private fun dsdMimeCandidate(id: Long, durationMs: Long = 200_000L) =
        candidate(id = id, durationMs = durationMs, mimeType = "audio/dsf", compressionType = null)

    private fun wvdsdCandidate(id: Long, durationMs: Long = 200_000L) =
        candidate(id = id, durationMs = durationMs, mimeType = "audio/x-wavpack", compressionType = "WVDSD")

    @Test
    fun `mime-keyed DSD candidate sorts into DSD_LAST, after every non-DSD candidate`() {
        val nonDsd = candidate(id = 1L)
        val dsd = dsdMimeCandidate(id = 2L)
        val result = BackfillOrderingCascade.order(
            candidates = listOf(dsd, nonDsd),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(1L, 2L), result.map { it.songId })
        assertEquals(BackfillOrderingCascade.Tier.CHEAPEST_FIRST, result[0].tier)
        assertEquals(BackfillOrderingCascade.Tier.DSD_LAST, result[1].tier)
    }

    @Test
    fun `WavPack-DSD (compressionType-keyed) candidate sorts into DSD_LAST, after every non-DSD candidate`() {
        val nonDsd = candidate(id = 1L)
        val wvdsd = wvdsdCandidate(id = 2L)
        val result = BackfillOrderingCascade.order(
            candidates = listOf(wvdsd, nonDsd),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(1L, 2L), result.map { it.songId })
        assertEquals(BackfillOrderingCascade.Tier.CHEAPEST_FIRST, result[0].tier)
        assertEquals(BackfillOrderingCascade.Tier.DSD_LAST, result[1].tier)
    }

    @Test
    fun `both DSD cohorts land in DSD_LAST together, mixed with a non-DSD residual`() {
        val nonDsd1 = candidate(id = 1L)
        val nonDsd2 = candidate(id = 2L)
        val dsdMime = dsdMimeCandidate(id = 3L)
        val wvdsd = wvdsdCandidate(id = 4L)

        val result = BackfillOrderingCascade.order(
            candidates = listOf(wvdsd, dsdMime, nonDsd2, nonDsd1),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        val nonDsdIds = result.filter { it.tier != BackfillOrderingCascade.Tier.DSD_LAST }.map { it.songId }
        val dsdIds = result.filter { it.tier == BackfillOrderingCascade.Tier.DSD_LAST }.map { it.songId }

        assertEquals(setOf(1L, 2L), nonDsdIds.toSet())
        assertEquals(setOf(3L, 4L), dsdIds.toSet())
        // Every non-DSD index precedes every DSD index in the final list.
        val lastNonDsdIndex = result.indexOfLast { it.tier != BackfillOrderingCascade.Tier.DSD_LAST }
        val firstDsdIndex = result.indexOfFirst { it.tier == BackfillOrderingCascade.Tier.DSD_LAST }
        assertTrue("every non-DSD candidate must precede every DSD candidate", lastNonDsdIndex < firstDsdIndex)
    }

    @Test
    fun `a DSD candidate is DEMOTED to DSD_LAST even when it would otherwise win tier 1 (played-neighborhood)`() {
        val dsd = dsdMimeCandidate(id = 1L)
        val nonDsd = candidate(id = 2L)

        val result = BackfillOrderingCascade.order(
            candidates = listOf(dsd, nonDsd),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(albumSiblingSongIds = listOf(1L)),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        // Despite being an album sibling (tier-1 eligible), the DSD candidate
        // is demoted to DSD_LAST — never promoted ahead of the non-DSD residual.
        assertEquals(BackfillOrderingCascade.Tier.DSD_LAST, result.first { it.songId == 1L }.tier)
        assertEquals(BackfillOrderingCascade.Tier.CHEAPEST_FIRST, result.first { it.songId == 2L }.tier)
        assertEquals(listOf(2L, 1L), result.map { it.songId })
    }

    @Test
    fun `a DSD candidate is DEMOTED to DSD_LAST even when it would otherwise win tier 2 (Sanctum hot-set)`() {
        val wvdsd = wvdsdCandidate(id = 1L)
        val nonDsd = candidate(id = 2L)

        val result = BackfillOrderingCascade.order(
            candidates = listOf(wvdsd, nonDsd),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(orderedSongIds = listOf(1L)),
        )

        assertEquals(BackfillOrderingCascade.Tier.DSD_LAST, result.first { it.songId == 1L }.tier)
        assertEquals(listOf(2L, 1L), result.map { it.songId })
    }

    @Test
    fun `DSD_LAST internal ordering is cost-ascending, songId tiebreak, same shape as CHEAPEST_FIRST`() {
        val expensiveDsd = dsdMimeCandidate(id = 1L, durationMs = 300_000L).copy(bitDepth = 24, sampleRate = 192_000)
        val cheapWvdsd = wvdsdCandidate(id = 2L, durationMs = 300_000L)

        val result = BackfillOrderingCascade.order(
            candidates = listOf(expensiveDsd, cheapWvdsd),
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        assertEquals(listOf(2L, 1L), result.map { it.songId })
        assertEquals(setOf(BackfillOrderingCascade.Tier.DSD_LAST), result.map { it.tier }.toSet())
    }

    @Test
    fun `every candidate still appears exactly once across all four tiers, DSD included`() {
        val candidates = (1L..8L).map { candidate(id = it) } +
            listOf(dsdMimeCandidate(id = 9L), wvdsdCandidate(id = 10L))
        val result = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = BackfillOrderingCascade.PlayedNeighborhoodInputs(
                albumSiblingSongIds = listOf(3L, 9L), // 9L is DSD — must still demote
            ),
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(orderedSongIds = listOf(5L, 10L)), // 10L is DSD
        )

        assertEquals(10, result.size)
        assertEquals((1L..10L).toSet(), result.map { it.songId }.toSet())
        assertEquals(BackfillOrderingCascade.Tier.DSD_LAST, result.first { it.songId == 9L }.tier)
        assertEquals(BackfillOrderingCascade.Tier.DSD_LAST, result.first { it.songId == 10L }.tier)
    }

    @Test
    fun `BackfillCandidateRow isDsd is the union of mime-keyed and compressionType-keyed signals`() {
        assertEquals(true, dsdMimeCandidate(id = 1L).isDsd)
        assertEquals(true, wvdsdCandidate(id = 2L).isDsd)
        assertEquals(false, candidate(id = 3L).isDsd)
        // Trailing-space DST/DSD compressionType (DFF CMPR 4CC convention) —
        // isWavPackDsd already trims; isDsd inherits that via delegation.
        assertEquals(true, candidate(id = 4L, mimeType = "audio/dff", compressionType = "DST ").isDsd)
    }
}
