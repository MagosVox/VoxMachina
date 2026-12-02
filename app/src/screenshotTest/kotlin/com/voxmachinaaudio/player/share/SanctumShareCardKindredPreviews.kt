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

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest

/**
 * Rite of the Kindred Seal G1.6: the screenshot preview of the card carrying every datum G1 added (the Vigil's six cells and four
 * lines, the covenant/wayward divider with the wayward laurels, stat lines and "Previous ranks attained" under tiered accolades,
 * per-DAC stat lines and tier priors, the ladder-rank principal title). The hours value "10247.5" is the seven-glyph worst case of
 * G-I2, so the preview also shows the stat bar's value ladder.
 *
 * Recorded (re-frozen) only at a seal (last at the G2 seal), on the Regent's word, with the other previews: `./gradlew updateDebugScreenshotTest`.
 */

private val kindredSnapshot = SanctumShareSnapshot(
    name = "Marti",
    issued = 1779321600L, // 2026-05-21 UTC midnight
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 10247.5,
        daysKindled = 3650,
        tracksHeardWhole = 98234,
        calendarStreakBest = 412,
        bpStreakCurrent = 61,
        bpStreakBest = 247,
        formatRows = listOf(
            SanctumShareSnapshot.HistogramRow("FLAC", 5200.0, 50.7),
            SanctumShareSnapshot.HistogramRow("DSD", 2900.0, 28.3),
            SanctumShareSnapshot.HistogramRow("ALAC", 1100.0, 10.7),
            SanctumShareSnapshot.HistogramRow("WAV", 800.0, 7.8),
            SanctumShareSnapshot.HistogramRow("AAC", 247.5, 2.4),
        ),
        fidelityRows = listOf(
            SanctumShareSnapshot.HistogramRow("Bit Perfect", 6100.0, 59.5),
            SanctumShareSnapshot.HistogramRow("Source Matching", 2400.0, 23.4),
            SanctumShareSnapshot.HistogramRow("Lossless Processing", 900.0, 8.8),
            SanctumShareSnapshot.HistogramRow("DSP Active", 500.0, 4.9),
            SanctumShareSnapshot.HistogramRow("Wide", 200.0, 2.0),
            SanctumShareSnapshot.HistogramRow("Heretical", 120.0, 1.2),
            SanctumShareSnapshot.HistogramRow("Penitent", 27.5, 0.3),
        ),
        topAlbums = listOf("Selected Ambient Works Vol. II", "Music for Airports", "Substrata"),
        topArtists = listOf("Brian Eno", "Aphex Twin", "Biosphere"),
        topTracks = listOf("Lichen", "Stakker Humanoid", "Kobresia"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 4187.4,
                laurels = listOf("Hallowed-Vessel", "The First Bond"),
                laurelCitations = listOf("A thousand hours in its keeping.", "The first wire you trusted."),
                laurelColors = listOf("Gold", "Auramite"),
                laurelConferredAt = listOf(1_730_000_000_000L, 1_690_000_000_000L),
                statLines = listOf(
                    "Most heard here: FLAC",
                    "Bit Perfect for 76% of its hours",
                    "Survived 3 recoverable faults",
                ),
                laurelPriorRanks = listOf(
                    listOf(
                        SanctumShareSnapshot.PriorRank("Forged-Vessel", 1_700_000_000_000L),
                        SanctumShareSnapshot.PriorRank("Tempered-Vessel", null),
                    ),
                    emptyList(),
                ),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "Schiit Modi 3",
                hours = 842.1,
                laurels = listOf("Tempered-Vessel"),
                laurelCitations = listOf("A hundred hours in its keeping."),
                laurelColors = listOf("WarmWhite"),
                laurelConferredAt = listOf(1_712_000_000_000L),
                statLines = listOf("Bit Perfect for 12% of its hours"),
                laurelPriorRanks = listOf(
                    listOf(SanctumShareSnapshot.PriorRank("Forged-Vessel", 1_705_000_000_000L)),
                ),
            ),
        ),
        laurels = listOf(
            "Adept of the Ten Taps",
            "Bearer of the First Step",
            "Acolyte-Sovereign of the Bit-Perfect Path",
            "Adept-Aspirant of the Tempered Hand",
            "Errant-Bound of the Heretical Road",
        ),
        laurelCitations = listOf(
            "You found the seam in the wall.",
            "You stepped off the covenant path.",
            "You have begun to tread the Golden Path.",
            "You shape the signal and lose nothing.",
            "You have stepped off the covenant path.",
        ),
        laurelColors = listOf("Auramite", "HereticalSulfur", "Blue", "WarmWhite", "HereticalSulfur"),
        laurelConferredAt = listOf(1_720_000_000_000L, 1_721_000_000_000L, 1_725_000_000_000L, 1_726_000_000_000L, null),
        laurelIsWayward = listOf(false, true, false, false, true),
        laurelStatLines = listOf(
            "",
            "",
            "41.0 hours of listening to the source, unaltered",
            "101.0 hours of touch without loss",
            "12.0 hours on the heretical road",
        ),
        laurelPriorRanks = listOf(
            emptyList(),
            emptyList(),
            listOf(
                SanctumShareSnapshot.PriorRank("Acolyte-Aspirant", 1_722_000_000_000L),
                SanctumShareSnapshot.PriorRank("Acolyte-Primus", null),
            ),
            listOf(
                SanctumShareSnapshot.PriorRank("Acolyte-Aspirant", 1_723_000_000_000L),
                SanctumShareSnapshot.PriorRank("Acolyte-Primus", 1_724_000_000_000L),
                SanctumShareSnapshot.PriorRank("Acolyte-Sovereign", 1_724_500_000_000L),
            ),
            listOf(SanctumShareSnapshot.PriorRank("Errant-First", 1_727_000_000_000L)),
        ),
        tracksStarted = 99120,
        calendarStreakCurrent = 9,
        longestSessionMs = 12_307_000L,
        bpCompletions = 8311,
        principalTitle = "ADEPT-ASPIRANT OF THE TEMPERED HAND",
    ),
)

@PreviewTest
@Preview(
    name = "Kindred (every added datum, worst-case hours)",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardKindredPreview() {
    SanctumShareCard(
        snapshot = kindredSnapshot,
    )
}
