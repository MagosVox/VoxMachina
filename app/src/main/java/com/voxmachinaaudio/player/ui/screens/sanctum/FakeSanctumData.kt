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

package com.voxmachinaaudio.player.ui.screens.sanctum

import com.voxmachinaaudio.player.ui.viewmodel.DacCard
import com.voxmachinaaudio.player.ui.viewmodel.DacCompactEntry
import com.voxmachinaaudio.player.ui.viewmodel.DacLaurel
import com.voxmachinaaudio.player.ui.viewmodel.EarnedLaurel
import com.voxmachinaaudio.player.ui.viewmodel.HardwareAnnalState
import com.voxmachinaaudio.player.ui.viewmodel.HistogramRow
import com.voxmachinaaudio.player.ui.viewmodel.LaurelColor
import com.voxmachinaaudio.player.ui.viewmodel.ListenerLaurelsState
import com.voxmachinaaudio.player.ui.viewmodel.LongVigilState
import com.voxmachinaaudio.player.ui.viewmodel.RefrainState
import com.voxmachinaaudio.player.ui.viewmodel.WitnessedAudibleState

/**
 * Canned preview data for the Sanctum screen — used to render every field of
 * every chapter at once so the visual layout can be reviewed without spending
 * months accumulating real audible-hours.
 *
 * **Cold scaffolding — no live caller.** The `BuildConfig.DEBUG`-gated render in
 * `MainActivity` is unwired because it created
 * a "what-you-see-is-not-what-you-sign" mismatch (debug listeners saw this
 * fake on screen, but the sealed surfaces read
 * the real, often-empty DAO state). This object is retained in
 * source as cold-storage for ad-hoc layout iteration: in a one-off branch,
 * pass `previewMode = true` to `SanctumScreen` at the MainActivity call
 * site and the fake data lights back up.
 *
 * R8 / minify will strip this object from any release build that doesn't
 * reach `previewMode = true` — keeping it here costs zero at runtime.
 */
@Suppress("unused")
internal object FakeSanctumData {

    val longVigil: LongVigilState = LongVigilState.Ready(
        daysKindled = 247L,
        audibleHours = 312.5,
        tracksHeardWhole = 1042L,
        tracksStarted = 1280L,
        waywardWholeTracks = 287L,
        calendarStreakCurrent = 14L,
        calendarStreakBest = 42L,
        // 4 hours 17 minutes = 4 * 3600_000 + 17 * 60_000 = 15_420_000 ms
        longestSessionMs = 15_420_000L,
        bpCompletions = 982L,
        bpStreakCurrent = 6L,
        bpStreakBest = 24L,
    )

    val witnessedAudible: WitnessedAudibleState = WitnessedAudibleState.Ready(
        formatRows = listOf(
            HistogramRow(label = "FLAC", hours = 187.4, sharePercent = 60.0),
            HistogramRow(label = "DSD", hours = 62.5, sharePercent = 20.0),
            HistogramRow(label = "ALAC", hours = 31.3, sharePercent = 10.0),
            HistogramRow(label = "MP3", hours = 18.8, sharePercent = 6.0),
            HistogramRow(label = "WAV", hours = 9.4, sharePercent = 3.0),
            HistogramRow(label = "OGG Vorbis", hours = 3.1, sharePercent = 1.0),
        ),
        fidelityRows = listOf(
            HistogramRow(label = "Bit Perfect", hours = 215.6, sharePercent = 69.0),
            HistogramRow(label = "Lossless Processing", hours = 81.2, sharePercent = 26.0),
            HistogramRow(label = "DSP Active", hours = 15.6, sharePercent = 5.0),
        ),
        totalAudibleMs = (312.5 * 3_600_000.0).toLong(),
    )

    val hardwareAnnal: HardwareAnnalState = HardwareAnnalState.Ready(
        featuredDacs = listOf(
            DacCard(
                friendlyName = "Topping E50",
                vidPid = "152A:8750",
                firstBoundDate = "2024-11-04",
                lastBoundDate = "2026-05-21",
                audibleHours = 187.4,
                audibleHoursFormatted = "187.4 hours",
                topFormatLine = "Most-heard format: FLAC (73%)",
                bpPercentLine = "Bit Perfect: 88% of 187.4 hours",
                faultsSurvivedLine = "4 faults survived",
                laurels = listOf(
                    DacLaurel(
                        title = "Hallowed-Vessel",
                        color = LaurelColor.Gold,
                        citation = "A hundred hours and more — the seal endures.",
                        // Mixed dated/undated fake
                        // surface for preview coverage. 2025-08-14 UTC.
                        conferredAt = 1755129600000L,
                    ),
                    DacLaurel(
                        title = "The First Bond",
                        color = LaurelColor.Auramite,
                        citation = "First conduit consecrated by the Engine.",
                        // First Bond derives from PerDacAggregates.firstSeenTs.
                        // 2024-11-04 UTC.
                        conferredAt = 1730678400000L,
                    ),
                    DacLaurel(
                        title = "Storm-Touched",
                        color = LaurelColor.Cautionary,
                        citation = "Faults endured; the signal held.",
                        // Null — undated, renders bare.
                        conferredAt = null,
                    ),
                ),
            ),
            DacCard(
                friendlyName = "iFi Hip-dac 3",
                vidPid = "20B1:3815",
                firstBoundDate = "2025-03-12",
                lastBoundDate = "2026-05-18",
                audibleHours = 78.9,
                audibleHoursFormatted = "78.9 hours",
                topFormatLine = "Most-heard format: DSD (54%)",
                bpPercentLine = "Bit Perfect: 92% of 78.9 hours",
                faultsSurvivedLine = null,
                laurels = listOf(
                    DacLaurel(
                        title = "Tempered-Vessel",
                        color = LaurelColor.Blue,
                        citation = "Fifty hours of faithful conduction.",
                        // 2026-01-22 UTC.
                        conferredAt = 1737504000000L,
                    ),
                ),
            ),
            DacCard(
                friendlyName = "(Unknown DAC)",
                vidPid = "0D8C:0014",
                firstBoundDate = "2025-09-30",
                lastBoundDate = "2025-10-02",
                audibleHours = 4.2,
                audibleHoursFormatted = "4.2 hours",
                topFormatLine = "Most-heard format: MP3 (98%)",
                bpPercentLine = "Bit Perfect: 12% of 4.2 hours",
                faultsSurvivedLine = null,
                laurels = emptyList(),
            ),
        ),
        otherDacs = listOf(
            DacCompactEntry(friendlyName = "Realtek USB Audio", firstBoundDate = "2024-12-15"),
            DacCompactEntry(friendlyName = "FiiO BTR7", firstBoundDate = "2025-06-08"),
            DacCompactEntry(friendlyName = "Apple USB-C Adapter", firstBoundDate = "2025-08-22"),
        ),
    )

    val refrain: RefrainState = RefrainState.Ready(
        albumWorkNames = listOf(
            "Selected Ambient Works Vol. II — Aphex Twin",
            "Music for Airports — Brian Eno",
            "OK Computer — Radiohead",
            "Spirit of Eden — Talk Talk",
            "Endtroducing… — DJ Shadow",
        ),
        artistWorkNames = listOf(
            "Brian Eno",
            "Aphex Twin",
            "Radiohead",
            "Boards of Canada",
            "Burial",
        ),
        trackWorkNames = listOf(
            "Lichen — Aphex Twin",
            "Avril 14th — Aphex Twin",
            "An Ending (Ascent) — Brian Eno",
            "Untrue — Burial",
            "Roygbiv — Boards of Canada",
        ),
    )

    val listenerLaurels: ListenerLaurelsState = ListenerLaurelsState.Ready(
        laurels = listOf(
            EarnedLaurel(
                rankPath = "The Returned",
                statLine = "After a season of silence, the Engine kindled again at your hand.",
                citation = "A return witnessed; the rite resumes.",
                color = LaurelColor.Auramite,
                classSortKey = 0,
                axisSortKey = "00_returned",
                // Mixed cohort exercise.
                // 2026-03-08 UTC.
                conferredAt = 1741392000000L,
            ),
            EarnedLaurel(
                rankPath = "Magister-Aspirant of the Cold Start",
                statLine = "247 days the Engine has kindled for you",
                citation = "A season of returns — the rite persists.",
                color = LaurelColor.Gold,
                classSortKey = 1,
                axisSortKey = "10_cold_start",
                // 2025-12-12 UTC.
                conferredAt = 1734998400000L,
            ),
            EarnedLaurel(
                rankPath = "Magister of the Long Vigil",
                statLine = "312.5 hours of audible-time",
                citation = "The hours mount; the vigil holds.",
                color = LaurelColor.Gold,
                classSortKey = 1,
                axisSortKey = "20_long_vigil",
                // Null — undated, renders bare.
                conferredAt = null,
            ),
            EarnedLaurel(
                rankPath = "Custos of the Unbroken Chain",
                statLine = "Best unaltered streak: 24 tracks",
                citation = "Chain unbroken — the path stays clean.",
                color = LaurelColor.WarmWhite,
                classSortKey = 2,
                axisSortKey = "30_unaltered_streak",
                // 2026-04-19 UTC.
                conferredAt = 1745020800000L,
            ),
            EarnedLaurel(
                rankPath = "Adept of the Witnessed Audible",
                statLine = "Six formats borne; the catalog widens.",
                citation = "Of many tongues, one Engine.",
                color = LaurelColor.WarmWhite,
                classSortKey = 3,
                axisSortKey = "40_format_breadth",
            ),
            EarnedLaurel(
                rankPath = "Adept of the Ten Taps",
                statLine = "The Sanctum opened at your tenth strike.",
                citation = "Curiosity rewarded; the wall parts.",
                color = LaurelColor.WarmWhite,
                classSortKey = 3,
                axisSortKey = "90_ten_taps",
            ),
            EarnedLaurel(
                rankPath = "Acolyte of the Faithful Refrain",
                statLine = "47 distinct return-days to a single work.",
                citation = "The work calls; you answer.",
                color = LaurelColor.Blue,
                classSortKey = 4,
                axisSortKey = "50_refrain",
            ),
            EarnedLaurel(
                rankPath = "Acolyte of the Living Catalog",
                statLine = "1,280 tracks witnessed in the Archive.",
                citation = "The library grows; the Engine knows.",
                color = LaurelColor.Blue,
                classSortKey = 4,
                axisSortKey = "60_catalog_size",
            ),
        ),
    )
}
