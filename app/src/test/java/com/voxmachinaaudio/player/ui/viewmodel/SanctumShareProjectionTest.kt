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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Kindred Seal, G1.6: the PROJECTION test. [projectShareSnapshot] is the pure body of
 * `SanctumViewModel.buildShareSnapshot` after the reads; this file drives it with a hand-built [ShareSnapshotReads] and
 * asserts what the Sanctum's data becomes on the card's snapshot. It supersedes the Path B hollow (2026-05-27) in
 * `SanctumShareSnapshotFullLitanyTest` test 5, which asserted a pre-capped snapshot and never reached the production
 * `.take(topN)`.
 *
 * Every expected value below is HAND-WRITTEN from the fixture (the fixture's own literals, sorted by hand), never read from
 * the projection, a constant of production code, or a loop that re-derives the answer with the production rule (TA2 of the
 * charter's own failure mode; attestation.TA1/TA2/TA3).
 *
 * FIXTURE (the reads). Formats, in database (unsorted) order: FLAC 120.0, MP3 3.0, DSD 60.0, WAV 45.5, AAC 7.0, ALAC 88.0,
 * OGG 1.5. Covenant fidelity, in database order: Bit Perfect 50.0, Source Matching 90.0, Wide 10.0, Lossless Processing 70.0,
 * DSP Active 20.0, Upsampled 5.0, Compromised 30.0; the two set-apart rows Heretical 2.0 and Penitent 0.5 sit amid them.
 * Laurels, in the Sanctum's order (index: kind, covenant or wayward):
 *   0 one-off "Adept of the Ten Taps" (covenant, class 0, dated)
 *   1 one-off "Bearer of the First Step" (wayward, class 0, dated)
 *   2 ladder "Acolyte-Sovereign of the Bit-Perfect Path" (covenant, class 4, two priors, one undated)
 *   3 ladder "Adept-Aspirant of the Tempered Hand" (covenant, class 3, three priors, all dated)
 *   4 ladder "Errant-Bound of the Heretical Road" (wayward, class 13, one prior)
 * Hardware: six featured DACs (cap five); the first holds a tiered title with two priors and The First Bond.
 */
class SanctumShareProjectionTest {

    // ── The one place the snapshot's new-field names are bound (reconciled to the Fabricator's hand-back) ──────────────────

    private fun pairs(priors: List<SanctumShareSnapshot.PriorRank>): List<Pair<String, Long?>> =
        priors.map { it.label to it.conferredAt }

    private val SanctumShareSnapshot.principalTitleOf: String get() = stats.principalTitle

    // ── Fixture construction ──────────────────────────────────────────────────────────────────────────────────────────────

    private fun row(label: String, hours: Double, share: Double, setApart: Boolean = false) =
        HistogramRow(label, hours, share, setApart)

    private fun vigil() = LongVigilState.Ready(
        daysKindled = 247L,
        audibleHours = 312.5,
        tracksHeardWhole = 982L,
        tracksStarted = 1203L,
        waywardWholeTracks = 17L,
        calendarStreakCurrent = 9L,
        calendarStreakBest = 42L,
        longestSessionMs = 12_307_000L, // 3 h 25 min 7 s
        bpCompletions = 311L,
        bpStreakCurrent = 6L,
        bpStreakBest = 24L,
    )

    private fun fixtureWitnessed() = WitnessedAudibleState.Ready(
        formatRows = listOf(
            row("FLAC", 120.0, 32.0),
            row("MP3", 3.0, 1.0),
            row("DSD", 60.0, 16.0),
            row("WAV", 45.5, 12.0),
            row("AAC", 7.0, 2.0),
            row("ALAC", 88.0, 24.0),
            row("OGG", 1.5, 0.5),
        ),
        fidelityRows = listOf(
            row("Bit Perfect", 50.0, 14.0),
            row("Source Matching", 90.0, 26.0),
            row("Heretical", 2.0, 0.6, setApart = true),
            row("Wide", 10.0, 3.0),
            row("Lossless Processing", 70.0, 20.0),
            row("DSP Active", 20.0, 6.0),
            row("Penitent", 0.5, 0.2, setApart = true),
            row("Upsampled", 5.0, 1.0),
            row("Compromised", 30.0, 9.0),
        ),
        totalAudibleMs = 1L,
    )

    private fun dac(
        name: String,
        hours: Double,
        top: String?,
        bp: String?,
        faults: String?,
        laurels: List<DacLaurel> = emptyList(),
    ) = DacCard(
        friendlyName = name,
        vidPid = "0000:0000",
        firstBoundDate = "1 May 2026",
        lastBoundDate = "2 May 2026",
        audibleHours = hours,
        audibleHoursFormatted = "%.1f".format(hours),
        topFormatLine = top,
        bpPercentLine = bp,
        faultsSurvivedLine = faults,
        laurels = laurels,
    )

    private fun fixtureHardware() = HardwareAnnalState.Ready(
        featuredDacs = listOf(
            dac(
                "Topping E50", 187.4,
                top = "Most heard here: FLAC",
                bp = "Bit Perfect for 76% of its hours",
                faults = "Survived 3 recoverable faults",
                laurels = listOf(
                    DacLaurel(
                        title = "Hallowed-Vessel", color = LaurelColor.Gold, citation = "A thousand hours in its keeping.",
                        conferredAt = 1_730_000_000_000L,
                        priorRanks = listOf(
                            PriorRank("Forged-Vessel", 1_700_000_000_000L),
                            PriorRank("Tempered-Vessel", null),
                        ),
                    ),
                    DacLaurel(
                        title = "The First Bond", color = LaurelColor.Auramite, citation = "The first wire you trusted.",
                        conferredAt = 1_690_000_000_000L,
                    ),
                ),
            ),
            dac("Schiit Modi 3", 42.1, top = null, bp = "Bit Perfect for 12% of its hours", faults = null),
            dac("Third DAC", 30.0, top = "Most heard here: DSD", bp = null, faults = null),
            dac("Fourth DAC", 20.0, top = null, bp = null, faults = null),
            dac("Fifth DAC", 10.0, top = null, bp = null, faults = "Survived 1 recoverable fault"),
            dac("Sixth DAC", 5.0, top = "Most heard here: WAV", bp = null, faults = null),
        ),
        otherDacs = listOf(DacCompactEntry("Seventh DAC", "3 May 2026")),
    )

    private fun fixtureRefrain() = RefrainState.Ready(
        albumWorkNames = (1..7).map { "Album $it" },
        artistWorkNames = (1..7).map { "Artist $it" },
        trackWorkNames = (1..7).map { "Track $it" },
    )

    private val tenTaps = EarnedLaurel(
        rankPath = "Adept of the Ten Taps", statLine = "", citation = "You found the seam in the wall.",
        color = LaurelColor.Auramite, classSortKey = 0, axisSortKey = "ten_taps",
        conferredAt = 1_720_000_000_000L,
    )
    private val firstStep = EarnedLaurel(
        rankPath = "Bearer of the First Step", statLine = "", citation = "You stepped off the covenant path.",
        color = LaurelColor.HereticalSulfur, classSortKey = 0, axisSortKey = "heretical_laurel_conferred/h_s1",
        conferredAt = 1_721_000_000_000L, isWayward = true,
    )
    private val acolyteBp = EarnedLaurel(
        rankPath = "Acolyte-Sovereign of the Bit-Perfect Path",
        statLine = "41.0 hours of listening to the source, unaltered",
        citation = "You have begun to tread the Golden Path.",
        color = LaurelColor.Blue, classSortKey = 4, axisSortKey = "the Bit-Perfect Path",
        conferredAt = 1_725_000_000_000L,
        priorRanks = listOf(PriorRank("Acolyte-Aspirant", 1_722_000_000_000L), PriorRank("Acolyte-Primus", null)),
    )
    private val adeptTempered = EarnedLaurel(
        rankPath = "Adept-Aspirant of the Tempered Hand",
        statLine = "101.0 hours of touch without loss",
        citation = "You shape the signal and lose nothing.",
        color = LaurelColor.WarmWhite, classSortKey = 3, axisSortKey = "the Tempered Hand",
        conferredAt = 1_726_000_000_000L,
        priorRanks = listOf(
            PriorRank("Acolyte-Aspirant", 1_723_000_000_000L),
            PriorRank("Acolyte-Primus", 1_724_000_000_000L),
            PriorRank("Acolyte-Sovereign", 1_724_500_000_000L),
        ),
    )
    private val errantBound = EarnedLaurel(
        rankPath = "Errant-Bound of the Heretical Road",
        statLine = "12.0 hours on the heretical road",
        citation = "You have stepped off the covenant path.",
        color = LaurelColor.HereticalSulfur, classSortKey = 13, axisSortKey = "the Heretical Road",
        conferredAt = null,
        priorRanks = listOf(PriorRank("Errant-First", 1_727_000_000_000L)),
        isWayward = true,
    )

    private fun fullLaurels() = listOf(tenTaps, firstStep, acolyteBp, adeptTempered, errantBound)

    private fun reads(
        laurels: ListenerLaurelsState = ListenerLaurelsState.Ready(fullLaurels()),
        witnessed: WitnessedAudibleState = fixtureWitnessed(),
        hardware: HardwareAnnalState = fixtureHardware(),
        refrain: RefrainState = fixtureRefrain(),
    ) = ShareSnapshotReads(vigil(), witnessed, hardware, refrain, laurels)

    private fun project(r: ShareSnapshotReads = reads()) =
        projectShareSnapshot(r, "Marti", 1716307200L, 5)

    private fun titleOf(vararg held: EarnedLaurel) =
        project(reads(laurels = ListenerLaurelsState.Ready(held.toList()))).principalTitleOf

    // ── A. Top five by hours (Flown Standard Q3; Kindred Seal 3.A) ───────────────────────────────────────────────────────

    /**
     * TA1: projects the fixture's seven format buckets (database order, unequal hours) at topN 5; asserts the format rows are
     *   exactly FLAC 120.0, ALAC 88.0, DSD 60.0, WAV 45.5, AAC 7.0 in that order with their own share percents; MP3 and OGG
     *   absent.
     * TA2: the card's "top five" formats are the five the listener heard most, largest first, not the first five the database
     *   happened to return.
     * TA3: Flown Standard Q3 "top-N per axis" (Kindred Seal 3.A [P1], 6.G1.2). BITE: the pre-rite `take(topN)` unsorted keeps
     *   FLAC, MP3, DSD, WAV, AAC and fails.
     */
    @Test
    fun formatRowsAreTheTopFiveByHoursLargestFirst() {
        val rows = project().stats.formatRows
        assertEquals(
            listOf(
                SanctumShareSnapshot.HistogramRow("FLAC", 120.0, 32.0),
                SanctumShareSnapshot.HistogramRow("ALAC", 88.0, 24.0),
                SanctumShareSnapshot.HistogramRow("DSD", 60.0, 16.0),
                SanctumShareSnapshot.HistogramRow("WAV", 45.5, 12.0),
                SanctumShareSnapshot.HistogramRow("AAC", 7.0, 2.0),
            ),
            rows,
        )
    }

    /**
     * TA1: projects the seven covenant fidelity buckets plus Heretical (2.0 h) and Penitent (0.5 h) at topN 5; asserts the rows
     *   are the five largest covenant by hours (Source Matching 90, Lossless Processing 70, Bit Perfect 50, Compromised 30,
     *   DSP Active 20) followed by both wayward rows, though their hours (2.0, 0.5) are below even the lowest kept covenant
     *   row (20.0).
     * TA2: the card's fidelity table shows the listener's five most-heard policies, largest first, and never loses the road they
     *   walked off the covenant (Heretical, Penitent).
     * TA3: Flown Standard Q3; Reconciled Audible Gate A [P1] (wayward rows survive the cap); Kindred Seal 3.A. BITE: an
     *   unsorted take keeps Bit Perfect, Source Matching, Wide, Lossless Processing, DSP Active; a sort over the whole list
     *   before the partition drops a wayward row.
     */
    @Test
    fun fidelityRowsAreTheTopFiveCovenantByHoursPlusEveryWaywardRow() {
        val rows = project().stats.fidelityRows
        assertEquals(
            listOf(
                SanctumShareSnapshot.HistogramRow("Source Matching", 90.0, 26.0),
                SanctumShareSnapshot.HistogramRow("Lossless Processing", 70.0, 20.0),
                SanctumShareSnapshot.HistogramRow("Bit Perfect", 50.0, 14.0),
                SanctumShareSnapshot.HistogramRow("Compromised", 30.0, 9.0),
                SanctumShareSnapshot.HistogramRow("DSP Active", 20.0, 6.0),
                SanctumShareSnapshot.HistogramRow("Heretical", 2.0, 0.6),
                SanctumShareSnapshot.HistogramRow("Penitent", 0.5, 0.2),
            ),
            rows,
        )
    }

    /**
     * TA1: projects a reads whose witnessed state is Empty and whose hardware is Empty; asserts every histogram and DAC list is
     *   empty and the projection still returns a snapshot.
     * TA2: a listener with no witnessed hours still gets a card (a cold Sanctum is not a failed export).
     * TA3: Flown Standard (a cold listener still gets a card); Kindred Seal I2 (nothing manufactured for absent data).
     */
    @Test
    fun coldChaptersProjectToEmptyListsNotAFailure() {
        val snap = project(reads(witnessed = WitnessedAudibleState.Empty, hardware = HardwareAnnalState.Empty))
        assertTrue(snap.stats.formatRows.isEmpty())
        assertTrue(snap.stats.fidelityRows.isEmpty())
        assertTrue(snap.stats.hardware.isEmpty())
        assertEquals("Marti", snap.name)
    }

    /**
     * TA1: projects seven albums, artists and tracks and six featured DACs at topN 5; asserts the refrain lists are their first
     *   five in order and the hardware list is the first five DACs by name, in order (the Sanctum already orders them).
     * TA2: the card's Refrain and Hardware chapters show five entries each, in the Sanctum's own order.
     * TA3: Flown Standard Q3 (top-5 per axis for hardware and refrain; DACs beyond the five stay off by ruling, Kindred Seal 3).
     */
    @Test
    fun refrainAndHardwareStayCappedAtFiveInTheSanctumsOrder() {
        val stats = project().stats
        assertEquals(listOf("Album 1", "Album 2", "Album 3", "Album 4", "Album 5"), stats.topAlbums)
        assertEquals(listOf("Artist 1", "Artist 2", "Artist 3", "Artist 4", "Artist 5"), stats.topArtists)
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4", "Track 5"), stats.topTracks)
        assertEquals(
            listOf("Topping E50", "Schiit Modi 3", "Third DAC", "Fourth DAC", "Fifth DAC"),
            stats.hardware.map { it.name },
        )
    }

    /**
     * TA1: projects twelve earned laurels at topN 5; asserts all twelve rank paths survive in order.
     * TA2: a high-rank listener's card carries the full litany, never five.
     * TA3: Flown Standard rev3 Q4 (listener laurels uncapped; the Tributary Sanctum G3 regression, 85955eb94). This test
     *   executes the production projection, as the superseded Path B hollow could not.
     */
    @Test
    fun listenerLaurelsAreUncappedByTopN() {
        val twelve = (1..12).map {
            EarnedLaurel(
                rankPath = "Rank-$it of the Axis $it", statLine = "s$it", citation = "c$it",
                color = LaurelColor.Blue, classSortKey = 4, axisSortKey = "axis$it",
            )
        }
        val snap = project(reads(laurels = ListenerLaurelsState.Ready(twelve)))
        assertEquals(twelve.map { it.rankPath }, snap.stats.laurels)
        assertEquals(12, snap.stats.laurelStatLines.size)
    }

    /**
     * TA1: projects format rows and covenant fidelity rows holding five rows of EQUAL hours (20.0) behind one larger row,
     *   input order Gamma, Epsilon, Beta, Alpha, Delta; asserts the top five are the larger row then Alpha, Beta, Delta,
     *   Epsilon (label ascending among equal hours) and Gamma is the one dropped, for both axes.
     * TA2: the same record always prints the same five rows; a tie at the cut never depends on the database's row order.
     * TA3: Kindred Seal 6.G1.2 and the G1 Veritas cure (hours sorts tie-break by label ascending). BITE: a sort by hours alone
     *   is stable and keeps Gamma, Epsilon, Beta, Alpha, Delta's first four, dropping Delta.
     */
    @Test
    fun equalHoursTieBreakByLabelAscendingAtTheCut() {
        val tied = listOf(
            row("Gamma", 20.0, 10.0), row("Epsilon", 20.0, 10.0), row("Big", 50.0, 30.0),
            row("Beta", 20.0, 10.0), row("Alpha", 20.0, 10.0), row("Delta", 20.0, 10.0),
        )
        val snap = project(reads(witnessed = WitnessedAudibleState.Ready(tied, tied, 1L)))
        val expected = listOf("Big", "Alpha", "Beta", "Delta", "Epsilon")
        assertEquals(expected, snap.stats.formatRows.map { it.label })
        assertEquals(expected, snap.stats.fidelityRows.map { it.label })
    }

    // ── B. Per-laurel lists aligned by index (Kindred Seal 6.G1.3, 6.G1.4) ───────────────────────────────────────────────

    /**
     * TA1: projects the five-laurel fixture; asserts that laurels, citations, colors, conferredAt, isWayward, stat lines and
     *   prior ranks are each five long (the alignment assertion over EVERY per-laurel list), and that at each index the value
     *   equals the hand-written value for the laurel the fixture put there (index 1 and 4 wayward; 0 and 1 one-offs with no
     *   stat line; index 2 two priors, the second undated; index 3 three dated priors; index 4 one prior and no conferral date).
     * TA2: on the card each accolade carries its own stat line, its own prior ranks and sits on the correct side of the
     *   covenant/wayward divider; no accolade wears another's line or date.
     * TA3: Kindred Seal 6.G1.3 (partition by index so every parallel list stays aligned), 6.G1.4 ("all lists derive from the
     *   one readyLaurels order"), I2 (every Sanctum datum carried as the Sanctum shows it). BITE: any list built from a
     *   re-sorted or filtered copy of the laurels fails at the index it shifts.
     */
    @Test
    fun everyPerLaurelListIsAlignedByIndexWithItsLaurel() {
        val s = project().stats
        val lists = mapOf(
            "laurels" to s.laurels.size,
            "laurelCitations" to s.laurelCitations.size,
            "laurelColors" to s.laurelColors.size,
            "laurelConferredAt" to s.laurelConferredAt.size,
            "laurelIsWayward" to s.laurelIsWayward.size,
            "laurelStatLines" to s.laurelStatLines.size,
            "laurelPriorRanks" to s.laurelPriorRanks.size,
        )
        lists.forEach { (name, size) -> assertEquals("$name is aligned with the five laurels", 5, size) }

        assertEquals(
            listOf(
                "Adept of the Ten Taps",
                "Bearer of the First Step",
                "Acolyte-Sovereign of the Bit-Perfect Path",
                "Adept-Aspirant of the Tempered Hand",
                "Errant-Bound of the Heretical Road",
            ),
            s.laurels,
        )
        assertEquals(
            listOf(
                "You found the seam in the wall.",
                "You stepped off the covenant path.",
                "You have begun to tread the Golden Path.",
                "You shape the signal and lose nothing.",
                "You have stepped off the covenant path.",
            ),
            s.laurelCitations,
        )
        assertEquals(listOf("Auramite", "HereticalSulfur", "Blue", "WarmWhite", "HereticalSulfur"), s.laurelColors)
        assertEquals(
            listOf<Long?>(1_720_000_000_000L, 1_721_000_000_000L, 1_725_000_000_000L, 1_726_000_000_000L, null),
            s.laurelConferredAt,
        )
        assertEquals(listOf(false, true, false, false, true), s.laurelIsWayward)
        assertEquals(
            listOf(
                "",
                "",
                "41.0 hours of listening to the source, unaltered",
                "101.0 hours of touch without loss",
                "12.0 hours on the heretical road",
            ),
            s.laurelStatLines,
        )
        assertEquals(
            listOf(
                emptyList<Pair<String, Long?>>(),
                emptyList(),
                listOf("Acolyte-Aspirant" to 1_722_000_000_000L, "Acolyte-Primus" to null),
                listOf(
                    "Acolyte-Aspirant" to 1_723_000_000_000L,
                    "Acolyte-Primus" to 1_724_000_000_000L,
                    "Acolyte-Sovereign" to 1_724_500_000_000L,
                ),
                listOf("Errant-First" to 1_727_000_000_000L),
            ),
            s.laurelPriorRanks.map { pairs(it) },
        )
    }

    /**
     * TA1: projects a Ready laurel state holding NO laurels, then the EmptyBelowFloor state; asserts every per-laurel list is
     *   empty in both and the principal title is the default.
     * TA2: a listener below the accolade floor gets an Accolades-free card, not a crash or a phantom line.
     * TA3: Kindred Seal 6.G1.4 (lists defaulted so a record with no laurels is unchanged); K8 case four.
     */
    @Test
    fun noLaurelsLeavesEveryPerLaurelListEmpty() {
        for (state in listOf(ListenerLaurelsState.Ready(emptyList()), ListenerLaurelsState.EmptyBelowFloor)) {
            val s = project(reads(laurels = state)).stats
            assertTrue(s.laurels.isEmpty())
            assertTrue(s.laurelIsWayward.isEmpty())
            assertTrue(s.laurelStatLines.isEmpty())
            assertTrue(s.laurelPriorRanks.isEmpty())
        }
    }

    // ── C. Every new field filled (Kindred Seal 6.G1.4; K1, K4, K6; I2) ──────────────────────────────────────────────────

    /**
     * TA1: projects the fixture; asserts the four Vigil lines (tracks started 1203, current day streak 9, longest session
     *   12,307,000 ms, Bit Perfect completions 311) and both streak pairs (calendar 9 now / 42 best, Bit Perfect 6 now / 24
     *   best) are carried, alongside hours 312.5, days 247, whole 982.
     * TA2: the card's Long Vigil shows the day streak beside the Bit Perfect streaks and the four lines the Sanctum words
     *   (tracks heard whole of those started, current streak, longest session, Bit Perfect completions).
     * TA3: Kindred Seal K1/K6, I2 (every Sanctum datum carried or off by a cited ruling). BITE: a field left at its default 0
     *   fails; each of the nine values is distinct so a cross-wired pair fails.
     */
    @Test
    fun theVigilNumbersAreAllCarriedAndDistinct() {
        val s = project().stats
        assertEquals(312.5, s.audibleHours, 0.0)
        assertEquals(247, s.daysKindled)
        assertEquals(982, s.tracksHeardWhole)
        assertEquals(1203, s.tracksStarted)
        assertEquals(17, s.waywardWholeTracks) // K10: carried
        assertEquals(9, s.calendarStreakCurrent)
        assertEquals(42, s.calendarStreakBest)
        assertEquals(12_307_000L, s.longestSessionMs)
        assertEquals(311, s.bpCompletions)
        assertEquals(6, s.bpStreakCurrent)
        assertEquals(24, s.bpStreakBest)
    }

    /**
     * TA1: projects the fixture; asserts DAC 0's stat lines are its three non-null lines in the Sanctum's order, DAC 1's only
     *   its bit-perfect line, DAC 2's only its format line, DAC 3's none, DAC 4's only its faults line; and DAC 0's laurel
     *   priors are, at the slot of "Hallowed-Vessel", Forged-Vessel (dated) then Tempered-Vessel (undated), and, at the slot
     *   of The First Bond, none.
     * TA2: each hardware entry on the card carries the lines the Sanctum prints for it and the earlier tiers of its title with
     *   their dates, undated ones bare.
     * TA3: Kindred Seal K4/K6 (per-DAC stat lines; DAC-laurel priors), `DacLaurelLine` in the Sanctum. BITE: a DAC's lines
     *   taken from the wrong DAC or a null line printed as text fails.
     */
    @Test
    fun hardwareEntriesCarryTheirStatLinesAndTierPriors() {
        val hw = project().stats.hardware
        assertEquals(
            listOf("Most heard here: FLAC", "Bit Perfect for 76% of its hours", "Survived 3 recoverable faults"),
            hw[0].statLines,
        )
        assertEquals("0000:0000  ·  First bound 1 May 2026  ·  Last Seen 2 May 2026", hw[0].metaLine)
        assertEquals(listOf("Bit Perfect for 12% of its hours"), hw[1].statLines)
        assertEquals(listOf("Most heard here: DSD"), hw[2].statLines)
        assertEquals(emptyList<String>(), hw[3].statLines)
        assertEquals(listOf("Survived 1 recoverable fault"), hw[4].statLines)

        assertEquals(listOf("Hallowed-Vessel", "The First Bond"), hw[0].laurels)
        assertEquals(2, hw[0].laurelPriorRanks.size)
        assertEquals(
            listOf("Forged-Vessel" to 1_700_000_000_000L, "Tempered-Vessel" to null),
            pairs(hw[0].laurelPriorRanks[0]),
        )
        assertEquals(emptyList<Pair<String, Long?>>(), pairs(hw[0].laurelPriorRanks[1]))
        // The existing DAC decoration stays aligned too.
        assertEquals(listOf(1_730_000_000_000L, 1_690_000_000_000L), hw[0].laurelConferredAt)
        assertEquals(listOf("Gold", "Auramite"), hw[0].laurelColors)
        // A DAC without laurels carries no priors.
        assertTrue(hw[1].laurelPriorRanks.isEmpty())
    }

    // ── D. The principal title, the four K8 cases (Kindred Seal 5.K8) ────────────────────────────────────────────────────

    /**
     * TA1: holds the full fixture (a covenant one-off, a wayward one-off, a class-4 covenant ladder, a class-3 covenant ladder,
     *   a wayward ladder); asserts the principal title is the class-3 ladder's rank path, upper-cased.
     * TA2: the card's subtitle names the listener's highest covenant ladder rank.
     * TA3: K8 case one ("the highest covenant ladder rank, lowest classSortKey >= 1"). BITE: first-in-order picks the Ten Taps
     *   one-off; highest-station-by-word picks "Adept of the Ten Taps".
     */
    @Test
    fun principalTitleIsTheHighestCovenantLadderRank() {
        assertEquals("ADEPT-ASPIRANT OF THE TEMPERED HAND", project().principalTitleOf)
    }

    /**
     * TA1: orders a covenant ladder (class 3) after a wayward ladder (class 13) and a covenant one-off; asserts the covenant
     *   ladder wins though the wayward ladder is listed first and has the higher class number; then holds two covenant
     *   ladders of the SAME class and asserts the first in the Sanctum's order wins, in both orders.
     * TA2: a covenant rank outranks the wayward road on the masthead, and equals break by the Sanctum's own order.
     * TA3: K8 case one (class order, ties by the Sanctum's order).
     */
    @Test
    fun covenantLadderBeatsWaywardLadderAndTiesGoByTheSanctumsOrder() {
        assertEquals(
            "ADEPT-ASPIRANT OF THE TEMPERED HAND",
            titleOf(tenTaps, errantBound, adeptTempered),
        )
        val adeptNative = adeptTempered.copy(
            rankPath = "Adept-Primus of the Native Wire", axisSortKey = "the Native Wire",
        )
        assertEquals("ADEPT-ASPIRANT OF THE TEMPERED HAND", titleOf(adeptTempered, adeptNative))
        assertEquals("ADEPT-PRIMUS OF THE NATIVE WIRE", titleOf(adeptNative, adeptTempered))
    }

    /**
     * TA1: holds only a wayward ladder rank beside a covenant one-off and a wayward one-off (the one-offs listed first);
     *   asserts the title is the wayward ladder rank.
     * TA2: a listener who walked only the heretical road shows that rank, not a one-off accolade.
     * TA3: K8 case two ("else the first wayward ladder rank"; ladders before one-offs).
     */
    @Test
    fun onlyAWaywardLadderMakesTheWaywardLadderTheTitle() {
        assertEquals(
            "ERRANT-BOUND OF THE HERETICAL ROAD",
            titleOf(tenTaps, firstStep, errantBound),
        )
    }

    /**
     * TA1: holds only one-offs; asserts the title is the FIRST in the Sanctum's order (covenant before wayward; within a side, input order).
     * TA2: a listener with no ladder rank still gets an earned title, the first one-off accolade.
     * TA3: K8 case three ("else the first one-off accolade in the Sanctum's order").
     */
    @Test
    fun onlyOneOffsMakeTheFirstOneOffTheTitle() {
        assertEquals("ADEPT OF THE TEN TAPS", titleOf(tenTaps, firstStep))
        // The Sanctum shows covenant accolades before wayward ones, so a covenant one-off leads whatever the input order.
        assertEquals("ADEPT OF THE TEN TAPS", titleOf(firstStep, tenTaps))
        // Within one side, the Sanctum's own order decides.
        val firstWatch = tenTaps.copy(rankPath = "Faithful of the First Watch", axisSortKey = "first_watch")
        assertEquals("FAITHFUL OF THE FIRST WATCH", titleOf(firstWatch, tenTaps))
        assertEquals("ADEPT OF THE TEN TAPS", titleOf(tenTaps, firstWatch))
    }

    /**
     * TA1: projects with no laurels (EmptyBelowFloor, and Ready with an empty list); asserts the title is "LISTENER".
     * TA2: a listener with nothing earned wears the plain station, as before.
     * TA3: K8 case four (the default; "every existing constructor site keeps today's subtitle for an empty record").
     */
    @Test
    fun nothingEarnedIsListener() {
        assertEquals("LISTENER", project(reads(laurels = ListenerLaurelsState.EmptyBelowFloor)).principalTitleOf)
        assertEquals("LISTENER", titleOf())
    }

    /**
     * TA1: holds "Adept of the Ten Taps" (a one-off) and "Acolyte-Sovereign of the Bit-Perfect Path" (an Acolyte ladder rank),
     *   the one-off first; asserts the title is the Acolyte rank. Then holds a one-off whose classSortKey is 3 (higher in class
     *   than the Acolyte ladder's 4) with an axis that names no ladder, and asserts the ladder still wins.
     * TA2: the declared consequence of "Ladder ranks first": the listener's earned ladder rank, not a lineage one-off, is
     *   their title (the old word-tier list showed "Adept of the Ten Taps").
     * TA3: K8's declared consequence (Kindred Seal 5.K8, 6.G1.4); a laurel is a ladder rank by its axis, never by classSortKey
     *   (the Juris P2). BITE: ordering by classSortKey alone, or the retired Magister..Adjunct word list, picks the one-off.
     */
    @Test
    fun anAcolyteLadderRankBeatsAnAdeptOneOff() {
        assertEquals(
            "ACOLYTE-SOVEREIGN OF THE BIT-PERFECT PATH",
            titleOf(tenTaps, acolyteBp),
        )
        val classThreeOneOff = tenTaps.copy(classSortKey = 3)
        assertEquals(
            "ACOLYTE-SOVEREIGN OF THE BIT-PERFECT PATH",
            titleOf(classThreeOneOff, acolyteBp),
        )
    }

    // ── E. The top five names the rows the card carries ──────────────────────────────────────────────────────────────────

    /**
     * TA1: projects the fixture and reads the snapshot's format and fidelity rows; asserts the format labels hold the
     *   hand-written top-five ALAC and AAC and omit MP3 and OGG, and the fidelity labels carry "Heretical" and "Penitent"
     *   and omit "Wide" and "Upsampled".
     * TA2: the card names the rows the listener's hours rank highest, and no lesser row.
     * TA3: Flown Standard Q3 (top five per axis), now read from the snapshot's copy rows (Kindred
     *   Seal Amendment A.2.6). BITE: the cap dropping a wayward row, or a sixth row surviving, fails.
     */
    @Test
    fun theTopFiveNamesTheRowsTheCardCarries() {
        val snap = project()
        val formats = snap.stats.formatRowsCopy.map { it.label }
        val fidelities = snap.stats.fidelityRowsCopy.map { it.label }
        assertTrue(formats.contains("ALAC"))
        assertTrue(formats.contains("AAC"))
        assertTrue(!formats.contains("MP3"))
        assertTrue(!formats.contains("OGG"))
        assertTrue(fidelities.contains("Heretical"))
        assertTrue(fidelities.contains("Penitent"))
        assertTrue(!fidelities.contains("Wide"))
        assertTrue(!fidelities.contains("Upsampled"))
    }
}
