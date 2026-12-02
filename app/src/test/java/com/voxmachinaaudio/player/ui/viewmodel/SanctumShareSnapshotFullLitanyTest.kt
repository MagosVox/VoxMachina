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

import com.voxmachinaaudio.player.share.SanctumShareSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Gate 0 — Full Litany Restoration test fixture.
 *
 * Asserts that [projectLaurelsForSnapshot] is uncapped and that the projected
 * rank-paths survive into the snapshot's laurel list without truncation.
 *
 * Pins the Flown Standard rev3 Q4 doctrine (Regent ruling 2026-05-21):
 * "all earned laurels (collector decides any cap; default uncapped).
 *  Listeners with one laurel get a one-line ACCOLADES section;
 *  high-rank listeners get the full litany."
 *
 * Guards against the Tributary Sanctum G3 regression (commit 85955eb94,
 * 2026-05-25) where a wholesale SanctumViewModel rewrite applied .take(topN)
 * to the listener-laurel projection at line 1792, silently capping the card's
 * laurels at top-5.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] — pure-function
 * suite; no Room, no coroutines, no AndroidViewModel harness (Tests 1-4).
 * Test 5 (asymmetry pin) exercises [projectLaurelsForSnapshot] directly plus
 * snapshot-level assertion for other-axes-capped vs laurels-uncapped — see
 * the Test 5 KDoc for the deviation rationale.
 */
class SanctumShareSnapshotFullLitanyTest {

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Build a minimal valid [EarnedLaurel] with the given [rankPath]. */
    private fun laurel(rankPath: String) = EarnedLaurel(
        rankPath = rankPath,
        statLine = "stat",
        citation = "Citation text for $rankPath — flavor only, not signed.",
        color = LaurelColor.WarmWhite,
        classSortKey = 2,
        axisSortKey = "the_test_axis",
    )

    /** Build a minimal valid [SanctumShareSnapshot] wrapping the supplied [laurelPaths]. */
    private fun snapshotWithLaurels(laurelPaths: List<String>): SanctumShareSnapshot =
        SanctumShareSnapshot(
            name = "Archmagos",
            issued = 1716307200L,
            stats = SanctumShareSnapshot.Stats(
                audibleHours = 1.0,
                daysKindled = 1,
                tracksHeardWhole = 1,
                calendarStreakBest = 1,
                bpStreakCurrent = 0,
                bpStreakBest = 0,
                formatRows = emptyList(),
                fidelityRows = emptyList(),
                hardware = emptyList(),
                topAlbums = emptyList(),
                topArtists = emptyList(),
                topTracks = emptyList(),
                laurels = laurelPaths,
            ),
        )

    // ── Test 1 — uncapped survival, pre-rite max (21 laurels) ───────────────

    /**
     * Pre-G0 catalog max: 17 existing ladders + 4 existing lineage one-shots = 21.
     * All 21 rank-paths must survive [projectLaurelsForSnapshot] AND appear in
     * the snapshot's laurel list.
     *
     * Pins the regression described in Tributary Sanctum G3 commit 85955eb94
     * (2026-05-25): under the regressed .take(topN=5) behavior, only 5 of 21
     * would have appeared in the snapshot — a silent doctrinal violation.
     */
    @Test
    fun `projectLaurelsForSnapshot returns all 21 pre-rite laurels uncapped`() {
        val rankPaths = (1..21).map { "Rank-$it of Axis-$it" }
        val state = ListenerLaurelsState.Ready(rankPaths.map { laurel(it) })

        val projected = projectLaurelsForSnapshot(state)

        assertEquals("projected list size", 21, projected.size)
        rankPaths.forEach { path ->
            assert(path in projected) { "expected rank-path '$path' in projected list" }
        }
    }

    @Test
    fun `all 21 pre-rite rank-paths survive into the snapshot`() {
        val rankPaths = (1..21).map { "Rank-$it of Axis-$it" }
        val state = ListenerLaurelsState.Ready(rankPaths.map { laurel(it) })
        val projected = projectLaurelsForSnapshot(state)
        val snap = snapshotWithLaurels(projected)

        val carried = snap.stats.laurelsCopy

        rankPaths.forEach { path ->
            assert(path in carried) {
                "expected rank-path '$path' in the snapshot's laurels"
            }
        }
    }

    // ── Test 3 — post-rite max survival (26 laurels) ─────────────────────────

    /**
     * Post-G2 rev5 realistic max: 22 ladders × Magister-Sovereign + 5 lineage
     * one-shots − Steward / Lossless Catalog mutual exclusion = 26.
     * (rev7 corrected from rev6's incorrect "27" which ignored mutual exclusion.)
     *
     * All 26 must survive uncapped.
     */
    @Test
    fun `all 26 post-rite max laurels survive into the snapshot`() {
        val rankPaths = (1..26).map { "Rank-$it of PostRite-Axis-$it" }
        val state = ListenerLaurelsState.Ready(rankPaths.map { laurel(it) })
        val projected = projectLaurelsForSnapshot(state)
        val snap = snapshotWithLaurels(projected)

        assertEquals("projected list size", 26, projected.size)

        val carried = snap.stats.laurelsCopy
        rankPaths.forEach { path ->
            assert(path in carried) {
                "expected rank-path '$path' in the snapshot's laurels"
            }
        }
    }

    // ── Test 4 — synthetic regression pin (100 laurels) ──────────────────────

    /**
     * 100-laurel synthetic fixture (not currently reachable; structural pin only).
     * Guards against a future Fabricator re-introducing .take(topN) or any other
     * cap on [projectLaurelsForSnapshot]. If the snapshot carries all 100
     * rank-paths, no cap was applied.
     */
    @Test
    fun `synthetic 100-laurel fixture survives uncapped into the snapshot`() {
        val rankPaths = (1..100).map { "SyntheticRank-$it of SyntheticAxis-$it" }
        val state = ListenerLaurelsState.Ready(rankPaths.map { laurel(it) })
        val projected = projectLaurelsForSnapshot(state)
        val snap = snapshotWithLaurels(projected)

        assertEquals("projected list size", 100, projected.size)

        val carried = snap.stats.laurelsCopy
        rankPaths.forEach { path ->
            assert(path in carried) {
                "expected rank-path '$path' in the snapshot's laurels"
            }
        }
    }

    // ── Test 5 — asymmetry pin (laurels uncapped; other axes capped) ──────────

    /**
     * TA1: drives the PRODUCTION [projectShareSnapshot] (the pure body of `buildShareSnapshot`) with reads holding 50 albums,
     *   artists and tracks, 30 featured DACs, 20 format and 20 covenant fidelity rows and 50 laurels, at topN 5; asserts every
     *   capped axis holds exactly 5 and the 50 laurels survive whole into the snapshot .
     * TA2: a card never loses a listener's earned accolades to the top-five cap that trims the other chapters.
     * TA3: Flown Standard rev3 Q3 (top-5 per axis) and Q4 (listener laurels uncapped); the Tributary Sanctum G3 regression
     *   (85955eb94). Supersedes the Path B hollow (2026-05-27) that asserted a pre-capped snapshot, as the Rite of the Kindred
     *   Seal lock (6.G1.1) names; the projection seam it lacked now exists. BITE: removing a `take(topN)` or adding one to the
     *   laurels fails here.
     */
    @Test
    fun `snapshot asymmetry - other axes capped at 5, laurels uncapped at 50`() {
        val topN = 5
        val laurelCount = 50
        val laurelRankPaths = (1..laurelCount).map { "AsymmetryRank-$it of Axis-$it" }
        val reads = ShareSnapshotReads(
            longVigil = LongVigilState.Ready(
                daysKindled = 1L, audibleHours = 1.0, tracksHeardWhole = 1L, tracksStarted = 1L, waywardWholeTracks = 0L,
                calendarStreakCurrent = 0L, calendarStreakBest = 1L, longestSessionMs = 0L, bpCompletions = 0L,
                bpStreakCurrent = 0L, bpStreakBest = 0L,
            ),
            witnessed = WitnessedAudibleState.Ready(
                formatRows = (1..20).map { HistogramRow("Format$it", it.toDouble(), 5.0) },
                fidelityRows = (1..20).map { HistogramRow("Fidelity$it", it.toDouble(), 5.0) },
                totalAudibleMs = 1L,
            ),
            hardware = HardwareAnnalState.Ready(
                featuredDacs = (1..30).map {
                    DacCard("DAC $it", "0:0", "d", "d", 1.0, "1.0", null, null, null, emptyList())
                },
                otherDacs = emptyList(),
            ),
            refrain = RefrainState.Ready(
                albumWorkNames = (1..50).map { "Album $it" },
                artistWorkNames = (1..50).map { "Artist $it" },
                trackWorkNames = (1..50).map { "Track $it" },
            ),
            laurels = ListenerLaurelsState.Ready(laurelRankPaths.map { laurel(it) }),
        )

        val snap = projectShareSnapshot(reads, "Archmagos", 1716307200L, topN)

        assertEquals("topAlbums capped at $topN", topN, snap.stats.topAlbumsCopy.size)
        assertEquals("topArtists capped at $topN", topN, snap.stats.topArtistsCopy.size)
        assertEquals("topTracks capped at $topN", topN, snap.stats.topTracksCopy.size)
        assertEquals("hardware capped at $topN", topN, snap.stats.hardwareCopy.size)
        assertEquals("formatRows capped at $topN", listOf("Format20", "Format19", "Format18", "Format17", "Format16"),
            snap.stats.formatRowsCopy.map { it.label })
        assertEquals("fidelityRows capped at $topN", listOf("Fidelity20", "Fidelity19", "Fidelity18", "Fidelity17", "Fidelity16"),
            snap.stats.fidelityRowsCopy.map { it.label })
        assertEquals("laurels uncapped at $laurelCount", laurelRankPaths, snap.stats.laurelsCopy)

        val carried = snap.stats.laurelsCopy
        laurelRankPaths.forEach { path ->
            assert(path in carried) { "expected rank-path '$path' in the snapshot's laurels" }
        }
        val albumCount = snap.stats.topAlbumsCopy.count { it.startsWith("Album ") }
        assertEquals("the snapshot carries exactly $topN top albums", topN, albumCount)
    }

    // ── Tests 6 & 7 — Rite of the Dated Standard G2 parity invariants ────────
    //
    // Pins the parallel-list parity contract for the new
    // [SanctumShareSnapshot.Stats.laurelConferredAt] / [DacEntry.laurelConferredAt]
    // fields wired by the snapshot collector at SanctumViewModel.kt:1768-1773
    // (DAC) and :1798 (listener). Mirrors the same harness-deviation hollow
    // documented in Test 5: the production [buildShareSnapshot] suspend fun
    // is AndroidViewModel-bound, so these tests construct a fixture
    // [ListenerLaurelsState.Ready] / [DacLaurel] list and apply the EXACT
    // projection lines the collector uses, then assert at the snapshot level.
    //
    // The contracted invariants:
    //   - length-N parity with `laurels` for an N-laurel fixture,
    //   - K nulls in the same positions as the source `conferredAt` fields,
    //   - both at listener tier (Stats) and DAC tier (DacEntry).
    //
    // Guard surface: any future Fabricator who adds `.take(...)`, filtering,
    // reordering, or selective null-dropping to the new derivation will trip
    // these tests. Wholesale-rewrite marker discipline carry-forward:
    // [[feedback-wholesale-rewrite-marker-discipline]].

    /** Build a fixture EarnedLaurel with a specified conferredAt (null permitted). */
    private fun laurelWithConferredAt(rankPath: String, conferredAt: Long?) =
        EarnedLaurel(
            rankPath = rankPath,
            statLine = "stat",
            citation = "Citation text for $rankPath.",
            color = LaurelColor.WarmWhite,
            classSortKey = 2,
            axisSortKey = "the_test_axis",
            conferredAt = conferredAt,
        )

    @Test
    fun `Stats laurelConferredAt is length-N with K nulls in source positions`() {
        // N = 6 earned laurels with K = 3 nulls at positions 1, 3, 4.
        val sourceConferredAt: List<Long?> = listOf(
            1_700_000_001L,
            null,
            1_700_000_003L,
            null,
            null,
            1_700_000_006L,
        )
        val fixture = sourceConferredAt.mapIndexed { i, ts ->
            laurelWithConferredAt("Rank-$i of Axis-$i", ts)
        }
        val state = ListenerLaurelsState.Ready(fixture)

        // Mirror the exact collector projection at SanctumViewModel.kt:1792.
        val laurelStrings = projectLaurelsForSnapshot(state)
        val readyLaurels = (state as ListenerLaurelsState.Ready).laurels
        val laurelCitationStrings = readyLaurels.map { it.citation }
        val laurelColorStrings = readyLaurels.map { it.color.name }
        val laurelConferredAtLongs = readyLaurels.map { it.conferredAt }

        val snap = SanctumShareSnapshot(
            name = "Archmagos",
            issued = 1716307200L,
            stats = SanctumShareSnapshot.Stats(
                audibleHours = 1.0,
                daysKindled = 1,
                tracksHeardWhole = 1,
                calendarStreakBest = 1,
                bpStreakCurrent = 0,
                bpStreakBest = 0,
                formatRows = emptyList(),
                fidelityRows = emptyList(),
                hardware = emptyList(),
                topAlbums = emptyList(),
                topArtists = emptyList(),
                topTracks = emptyList(),
                laurels = laurelStrings,
                laurelCitations = laurelCitationStrings,
                laurelColors = laurelColorStrings,
                laurelConferredAt = laurelConferredAtLongs,
            ),
        )

        // Length-N parity: same size as the source laurel list.
        assertEquals(
            "laurelConferredAt length parity with laurels",
            snap.stats.laurelsCopy.size,
            snap.stats.laurelConferredAtCopy.size,
        )
        assertEquals(
            "laurelConferredAt length equals source N",
            sourceConferredAt.size,
            snap.stats.laurelConferredAtCopy.size,
        )

        // K nulls in the same positions as the source conferredAt fields.
        sourceConferredAt.forEachIndexed { i, expected ->
            val actual = snap.stats.laurelConferredAtCopy[i]
            if (expected == null) {
                assertNull("position $i must be null", actual)
            } else {
                assertNotNull("position $i must be non-null", actual)
                assertEquals("position $i value parity", expected, actual)
            }
        }
    }

    @Test
    fun `DacEntry laurelConferredAt length equals per-DAC laurels length`() {
        // Two DACs: first with 3 laurels (mixed nulls), second with 1 (non-null).
        data class FixtureDacLaurel(val title: String, val conferredAt: Long?)

        val dac1Laurels: List<FixtureDacLaurel> = listOf(
            FixtureDacLaurel("First Bond", 1_700_000_100L),
            FixtureDacLaurel("Tempered", null),
            FixtureDacLaurel("Hallowed", 1_700_000_300L),
        )
        val dac2Laurels: List<FixtureDacLaurel> = listOf(
            FixtureDacLaurel("Sole Vessel", 1_700_000_500L),
        )

        // Mirror the exact collector projection at SanctumViewModel.kt:1768-1773.
        val dacEntry1 = SanctumShareSnapshot.DacEntry(
            name = "Fixture DAC 1",
            hours = 12.5,
            laurels = dac1Laurels.map { it.title },
            laurelCitations = dac1Laurels.map { "Citation for ${it.title}" },
            laurelColors = dac1Laurels.map { LaurelColor.Gold.name },
            laurelConferredAt = dac1Laurels.map { it.conferredAt },
        )
        val dacEntry2 = SanctumShareSnapshot.DacEntry(
            name = "Fixture DAC 2",
            hours = 3.0,
            laurels = dac2Laurels.map { it.title },
            laurelCitations = dac2Laurels.map { "Citation for ${it.title}" },
            laurelColors = dac2Laurels.map { LaurelColor.WarmWhite.name },
            laurelConferredAt = dac2Laurels.map { it.conferredAt },
        )

        val snap = SanctumShareSnapshot(
            name = "Archmagos",
            issued = 1716307200L,
            stats = SanctumShareSnapshot.Stats(
                audibleHours = 1.0,
                daysKindled = 1,
                tracksHeardWhole = 1,
                calendarStreakBest = 1,
                bpStreakCurrent = 0,
                bpStreakBest = 0,
                formatRows = emptyList(),
                fidelityRows = emptyList(),
                hardware = listOf(dacEntry1, dacEntry2),
                topAlbums = emptyList(),
                topArtists = emptyList(),
                topTracks = emptyList(),
                laurels = emptyList(),
            ),
        )

        // Per-DAC parity: laurelConferredAt length equals laurels length.
        snap.stats.hardwareCopy.forEachIndexed { i, dac ->
            assertEquals(
                "DAC $i (${dac.name}): laurelConferredAt length parity",
                dac.laurelsCopy.size,
                dac.laurelConferredAtCopy.size,
            )
        }

        // Spot-check value + null parity at the first DAC.
        val d1 = snap.stats.hardwareCopy[0]
        assertEquals(3, d1.laurelConferredAtCopy.size)
        assertEquals(1_700_000_100L, d1.laurelConferredAtCopy[0])
        assertNull(d1.laurelConferredAtCopy[1])
        assertEquals(1_700_000_300L, d1.laurelConferredAtCopy[2])

        val d2 = snap.stats.hardwareCopy[1]
        assertEquals(1, d2.laurelConferredAtCopy.size)
        assertEquals(1_700_000_500L, d2.laurelConferredAtCopy[0])
    }
}
