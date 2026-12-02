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

package com.voxmachinaaudio.player.share

import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Rite of the Dated Standard — G1 parity-invariant test.
 *
 * Verifies the init-block size-parity require() on the new
 * `laurelConferredAt` decoration field in both [SanctumShareSnapshot.Stats]
 * and [SanctumShareSnapshot.DacEntry]. Mirrors the precedent established for
 * `laurelCitations` and `laurelColors`: when the parallel list is non-empty,
 * its length MUST equal `laurels.size`; an empty list is permitted (legacy /
 * defaulted callers).
 *
 * Decoration-not-record: the field is plain card content; nothing is signed (Kindred Seal Amendment A).
 */
class SanctumShareSnapshotParityInvariantTest {

    @Test
    fun statsLaurelConferredAtSizeMismatchThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            SanctumShareSnapshot.Stats(
                audibleHours = 0.0,
                daysKindled = 0,
                tracksHeardWhole = 0,
                calendarStreakBest = 0,
                bpStreakCurrent = 0,
                bpStreakBest = 0,
                formatRows = emptyList(),
                fidelityRows = emptyList(),
                hardware = emptyList(),
                topAlbums = emptyList(),
                topArtists = emptyList(),
                topTracks = emptyList(),
                laurels = listOf("a", "b"),
                laurelConferredAt = listOf(1L),
            )
        }
    }

    @Test
    fun statsLaurelConferredAtEmptyIsPermitted() {
        // Default empty list — legacy callers continue to compile and pass.
        SanctumShareSnapshot.Stats(
            audibleHours = 0.0,
            daysKindled = 0,
            tracksHeardWhole = 0,
            calendarStreakBest = 0,
            bpStreakCurrent = 0,
            bpStreakBest = 0,
            formatRows = emptyList(),
            fidelityRows = emptyList(),
            hardware = emptyList(),
            topAlbums = emptyList(),
            topArtists = emptyList(),
            topTracks = emptyList(),
            laurels = listOf("a", "b"),
        )
    }

    @Test
    fun statsLaurelConferredAtMatchingSizePermitsNulls() {
        // Index-aligned nulls (pre-Dated-Laurel cohort) are valid.
        SanctumShareSnapshot.Stats(
            audibleHours = 0.0,
            daysKindled = 0,
            tracksHeardWhole = 0,
            calendarStreakBest = 0,
            bpStreakCurrent = 0,
            bpStreakBest = 0,
            formatRows = emptyList(),
            fidelityRows = emptyList(),
            hardware = emptyList(),
            topAlbums = emptyList(),
            topArtists = emptyList(),
            topTracks = emptyList(),
            laurels = listOf("a", "b"),
            laurelConferredAt = listOf(1_700_000_000_000L, null),
        )
    }

    @Test
    fun dacEntryLaurelConferredAtSizeMismatchThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            SanctumShareSnapshot.DacEntry(
                name = "TestDac",
                hours = 0.0,
                laurels = listOf("a", "b"),
                laurelConferredAt = listOf(1L),
            )
        }
    }

    @Test
    fun dacEntryLaurelConferredAtEmptyIsPermitted() {
        SanctumShareSnapshot.DacEntry(
            name = "TestDac",
            hours = 0.0,
            laurels = listOf("a", "b"),
        )
    }

    @Test
    fun dacEntryLaurelConferredAtMatchingSizePermitsNulls() {
        SanctumShareSnapshot.DacEntry(
            name = "TestDac",
            hours = 0.0,
            laurels = listOf("a", "b"),
            laurelConferredAt = listOf(null, 1_700_000_000_000L),
        )
    }
    // ── Rite of the Kindred Seal G1: the new per-laurel lists (campaign 6.G1.4) ─────────────────────────────────────────
    //
    // TA1: constructs Stats / DacEntry with a per-laurel list whose length differs from `laurels` (must throw), is empty
    //   (must construct), and equals `laurels` in length (must construct), for each new list: laurelIsWayward,
    //   laurelStatLines, laurelPriorRanks on Stats; laurelPriorRanks on DacEntry.
    // TA2: a snapshot whose accolade lists have drifted apart is refused at construction, so the card can never print one
    //   accolade's stat line, prior ranks or divider side under another accolade.
    // TA3: Kindred Seal 6.G1.3/6.G1.4 ("each with a size require like SanctumShareSnapshot.kt:160-177, defaulted so every
    //   constructor site compiles unchanged"); the Dated Standard's parity precedent above. BITE: a missing require leaves the
    //   mismatch tests red; a require that rejects empty leaves the empty tests red.

    private fun statsWith(
        laurels: List<String>,
        laurelIsWayward: List<Boolean> = emptyList(),
        laurelStatLines: List<String> = emptyList(),
        laurelPriorRanks: List<List<SanctumShareSnapshot.PriorRank>> = emptyList(),
    ) = SanctumShareSnapshot.Stats(
        audibleHours = 0.0,
        daysKindled = 0,
        tracksHeardWhole = 0,
        calendarStreakBest = 0,
        bpStreakCurrent = 0,
        bpStreakBest = 0,
        formatRows = emptyList(),
        fidelityRows = emptyList(),
        hardware = emptyList(),
        topAlbums = emptyList(),
        topArtists = emptyList(),
        topTracks = emptyList(),
        laurels = laurels,
        laurelIsWayward = laurelIsWayward,
        laurelStatLines = laurelStatLines,
        laurelPriorRanks = laurelPriorRanks,
    )

    private fun prior(label: String, at: Long?) = SanctumShareSnapshot.PriorRank(label, at)

    // TA1: a wayward-flag list of the wrong length is refused. TA2: the covenant/wayward divider can never put an accolade on the wrong side.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun statsLaurelIsWaywardSizeMismatchThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            statsWith(listOf("a", "b"), laurelIsWayward = listOf(true))
        }
    }

    // TA1: empty and index-aligned wayward-flag lists construct. TA2: legacy cards still render, all covenant.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun statsLaurelIsWaywardEmptyAndMatchingArePermitted() {
        statsWith(listOf("a", "b"))
        statsWith(listOf("a", "b"), laurelIsWayward = listOf(false, true))
    }

    // TA1: a stat-line list of the wrong length is refused. TA2: no accolade wears another accolade's stat line.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun statsLaurelStatLinesSizeMismatchThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            statsWith(listOf("a", "b"), laurelStatLines = listOf("one", "two", "three"))
        }
    }

    // TA1: empty and aligned stat-line lists construct. TA2: accolades without a stat line still render.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun statsLaurelStatLinesEmptyAndMatchingArePermitted() {
        statsWith(listOf("a", "b"))
        statsWith(listOf("a", "b"), laurelStatLines = listOf("", "41.0 hours"))
    }

    // TA1: a prior-ranks list of the wrong length is refused. TA2: no accolade lists another ladder's previous ranks.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun statsLaurelPriorRanksSizeMismatchThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            statsWith(listOf("a", "b"), laurelPriorRanks = listOf(listOf(prior("x", 1L))))
        }
    }

    // TA1: empty and aligned prior-ranks lists construct (one undated prior). TA2: undated priors show bare, absent priors show nothing.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun statsLaurelPriorRanksEmptyAndMatchingArePermitted() {
        statsWith(listOf("a", "b"))
        // Index-aligned: laurel "a" holds two priors (one undated), laurel "b" none.
        statsWith(listOf("a", "b"), laurelPriorRanks = listOf(listOf(prior("x", 1L), prior("y", null)), emptyList()))
    }

    // TA1: a DAC prior-ranks list of the wrong length is refused. TA2: no DAC title lists another title's earlier tiers.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun dacEntryLaurelPriorRanksSizeMismatchThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            SanctumShareSnapshot.DacEntry(
                name = "TestDac",
                hours = 0.0,
                laurels = listOf("a", "b"),
                laurelPriorRanks = listOf(listOf(prior("x", 1L))),
            )
        }
    }

    // TA1: empty and aligned DAC prior-ranks lists construct. TA2: DACs without tier history still render.
    // TA3: Kindred Seal 6.G1.4 (size require on every per-laurel list; parity precedent above).
    @Test
    fun dacEntryLaurelPriorRanksEmptyAndMatchingArePermitted() {
        SanctumShareSnapshot.DacEntry(name = "TestDac", hours = 0.0, laurels = listOf("a", "b"))
        SanctumShareSnapshot.DacEntry(
            name = "TestDac",
            hours = 0.0,
            laurels = listOf("a", "b"),
            laurelPriorRanks = listOf(listOf(prior("Forged-Vessel", null)), emptyList()),
        )
    }
}
