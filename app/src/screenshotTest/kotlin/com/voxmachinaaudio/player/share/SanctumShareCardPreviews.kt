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
 * Screenshot-test previews for [SanctumShareCard].
 *
 * The card is now a *variable-height specimen sheet* at 1080-dp fixed width.
 * Previews allocate generous `heightDp` (up to 4500 dp for the rich case)
 * so the preview tool captures the entire natural composition without
 * clipping. Production rendering uses `View.MeasureSpec.UNSPECIFIED` on the
 * height axis and creates the bitmap at the measured height — there is no
 * production analogue of these large preview heights.
 *
 * Three cases:
 *  1. Rich (Marti) — top-5 per axis, 2 DACs with per-DAC laurels, 5 laurels.
 *     Demonstrates the densest reasonable card.
 *  2. Sparse (Newcomer) — minimal data; demonstrates degenerate-case grace.
 *  3. Max-name pathological — 24-codepoint name with wide-glyph + diacritic
 *     + RLM; confirms hero typography survives the R9 boundary.
 *
 * Run:  ./gradlew updateDebugScreenshotTest
 */

private val richSnapshot = SanctumShareSnapshot(
    name = "Marti",
    issued = 1779321600L, // 2026-05-21 UTC midnight
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 312.5,
        daysKindled = 247,
        tracksHeardWhole = 982,
        calendarStreakBest = 42,
        bpStreakCurrent = 6,
        bpStreakBest = 24,
        formatRows = listOf(
            SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 59.9),
            SanctumShareSnapshot.HistogramRow("DSD", 84.6, 27.1),
            SanctumShareSnapshot.HistogramRow("WAV", 28.0, 9.0),
            SanctumShareSnapshot.HistogramRow("MP3", 12.5, 4.0),
        ),
        fidelityRows = listOf(
            SanctumShareSnapshot.HistogramRow("Bit Perfect", 142.0, 45.4),
            SanctumShareSnapshot.HistogramRow("Source Matching", 98.4, 31.5),
            SanctumShareSnapshot.HistogramRow("Wide", 72.1, 23.1),
        ),
        topAlbums = listOf(
            "Selected Ambient Works Vol. II — Aphex Twin",
            "Music for Airports — Brian Eno",
            "Substrata — Biosphere",
            "Geogaddi — Boards of Canada",
            "Pop. 1280 — Death Grips",
        ),
        topArtists = listOf(
            "Brian Eno",
            "Aphex Twin",
            "Biosphere",
            "Boards of Canada",
            "Tim Hecker",
        ),
        topTracks = listOf(
            "Lichen — Aphex Twin",
            "1/1 — Brian Eno",
            "Kobresia — Biosphere",
            "Dayvan Cowboy — Boards of Canada",
            "Black Refraction — Tim Hecker",
        ),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 187.4,
                laurels = listOf("Hallowed Vessel", "Pure Output"),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "Schiit Modi 3",
                hours = 84.6,
                laurels = listOf("Vessel of Choice"),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "Apple USB-C Dongle",
                hours = 40.5,
                laurels = emptyList(),
            ),
        ),
        laurels = listOf(
            "Magister of the Long Vigil",
            "Custos of the Unbroken Chain",
            "Adept of the Witnessed Audible",
            "Adjunct of the Sealed Witness",
            "Inheritor of the Bit Perfect Rite",
        ),
    ),
)

private val sparseSnapshot = SanctumShareSnapshot(
    name = "Newcomer",
    issued = 1779321600L, // 2026-05-21 UTC midnight
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 4.2,
        daysKindled = 2,
        tracksHeardWhole = 8,
        calendarStreakBest = 2,
        bpStreakCurrent = 1,
        bpStreakBest = 3,
        formatRows = listOf(
            SanctumShareSnapshot.HistogramRow("FLAC", 4.2, 100.0),
        ),
        fidelityRows = listOf(
            SanctumShareSnapshot.HistogramRow("Source Matching", 4.2, 100.0),
        ),
        topAlbums = listOf("Untitled — Various"),
        topArtists = listOf("Various"),
        topTracks = listOf("First Listen"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Built-in Output",
                hours = 4.2,
                laurels = emptyList(),
            ),
        ),
        laurels = listOf("Adjunct of the Threshold"),
    ),
)

private val maxNameSnapshot = richSnapshot.copy(name = "幻覺naïve‏music listener")

// ── maxEarnedSnapshot — G3.2 (Wider Measure): 26-laurel max-earned card ─────────────────
//
// Represents a post-Wider-Measure max realistic earned-laurel surface:
//   • 22 ladders at Magister-Sovereign (the catalog now holds 23 axes; the Modulated Wire is
//     the 23rd and this fixture omits it)
//   • 4 lineage one-shots (Ten Taps + First Watch + Lossless Catalog + DSD-Rich Catalog)
//     — Steward is mutually exclusive with Lossless Catalog; worst-case lossless-summit
//     listener omits Steward.
//   • 5 DACs × 8 per-DAC laurels (11 max since the Vessel of the Modulated Wire; the fixture
//     models 8 per DAC)
//
// Height budget: §V Accolades adds 21 LaurelLines × ~104dp ≈ +2,200dp over the 5-laurel
// richSnapshot baseline; §III HARDWARE adds 20 per-DAC rows × ~50dp ≈ +1,000dp.
// Total worst-case natural height ≈ 10,600dp. The 11,500dp floor preserves ~900dp margin
// for the Play QR tail. Spec: Wider Measure G3.2 (height budget floor ≥ 11,500dp).
private val maxEarnedSnapshot = SanctumShareSnapshot(
    name = "Marti",
    issued = 1779321600L, // 2026-05-21 UTC midnight
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 4200.0,
        daysKindled = 1847,
        tracksHeardWhole = 58420,
        calendarStreakBest = 365,
        bpStreakCurrent = 42,
        bpStreakBest = 180,
        formatRows = listOf(
            SanctumShareSnapshot.HistogramRow("FLAC", 2100.0, 50.0),
            SanctumShareSnapshot.HistogramRow("DSD", 1260.0, 30.0),
            SanctumShareSnapshot.HistogramRow("WAV", 420.0, 10.0),
            SanctumShareSnapshot.HistogramRow("MP3", 252.0, 6.0),
            SanctumShareSnapshot.HistogramRow("AIFF", 168.0, 4.0),
        ),
        fidelityRows = listOf(
            SanctumShareSnapshot.HistogramRow("Bit Perfect", 1890.0, 45.0),
            SanctumShareSnapshot.HistogramRow("Source Matching", 1260.0, 30.0),
            SanctumShareSnapshot.HistogramRow("DSP Active", 1050.0, 25.0),
        ),
        topAlbums = listOf(
            "Selected Ambient Works Vol. II — Aphex Twin",
            "Music for Airports — Brian Eno",
            "Substrata — Biosphere",
            "Geogaddi — Boards of Canada",
            "Pop. 1280 — Death Grips",
        ),
        topArtists = listOf(
            "Brian Eno",
            "Aphex Twin",
            "Biosphere",
            "Boards of Canada",
            "Tim Hecker",
        ),
        topTracks = listOf(
            "Lichen — Aphex Twin",
            "1/1 — Brian Eno",
            "Kobresia — Biosphere",
            "Dayvan Cowboy — Boards of Canada",
            "Black Refraction — Tim Hecker",
        ),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 2100.0,
                laurels = listOf(
                    "Hallowed Vessel", "Pure Output", "Sole Vessel", "Returned",
                    "Native Wire", "Hi-Res Truth", "Storm-Touched", "BP Bearer",
                ),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "Schiit Modi 3",
                hours = 1260.0,
                laurels = listOf(
                    "Vessel of Choice", "First Bond", "Tiered Service",
                    "Pulse-Density Bearer", "Quiet Wire", "Returned",
                    "Native Wire", "Hi-Res Truth",
                ),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "Chord Mojo 2",
                hours = 420.0,
                laurels = listOf(
                    "Hallowed Vessel", "Pure Output", "Native Wire",
                    "Hi-Res Truth", "BP Bearer", "Quiet Wire",
                    "Tiered Service", "First Bond",
                ),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "RME ADI-2 DAC",
                hours = 252.0,
                laurels = listOf(
                    "Vessel of Choice", "Storm-Touched", "Pulse-Density Bearer",
                    "Returned", "Native Wire", "Tiered Service",
                    "Hi-Res Truth", "BP Bearer",
                ),
            ),
            SanctumShareSnapshot.DacEntry(
                name = "Apple USB-C Dongle",
                hours = 168.0,
                laurels = listOf(
                    "First Bond", "Quiet Wire", "Tiered Service",
                    "Returned", "Native Wire", "Hi-Res Truth",
                    "BP Bearer", "Vessel of Choice",
                ),
            ),
        ),
        // 22 ladders at Magister-Sovereign + 4 lineage one-shots = 26 laurels
        laurels = listOf(
            // 22 ladders (Magister-Sovereign)
            "Magister-Sovereign of the Bit-Perfect Path",
            "Magister-Sovereign of the Cantor's Anchor",
            "Magister-Sovereign of the Codex Machina",
            "Magister-Sovereign of the Cold Start",
            "Magister-Sovereign of the Convolver's Tail",
            "Magister-Sovereign of the Dawn",
            "Magister-Sovereign of the Disciplined Hand",
            "Magister-Sovereign of the Full Cycle",
            "Magister-Sovereign of the High-Res Truth",
            "Magister-Sovereign of the Long Vigil",
            "Magister-Sovereign of the Native Wire",
            "Magister-Sovereign of the Pulse-Density Path",
            "Magister-Sovereign of the Storm",
            "Magister-Sovereign of the Tail",
            "Magister-Sovereign of the Tailored",
            "Magister-Sovereign of the Tempered Hand",
            "Magister-Sovereign of the Twilight Watch",
            "Magister-Sovereign of the Unhastened",
            "Magister-Sovereign of the Verifiable Chain",
            "Magister-Sovereign of the Vessels",
            "Magister-Sovereign of the Catalog",
            "Magister-Sovereign of the Witching Hour",
            // 4 lineage one-shots
            "Adept of the Ten Taps",
            "Faithful of the First Watch",
            "Keeper of the Lossless Catalog",
            "Keeper of the DSD-Rich Catalog",
        ),
    ),
)

@Composable
private fun Card(snapshot: SanctumShareSnapshot) {
    SanctumShareCard(
        snapshot = snapshot,
    )
}

// Note on preview rendering:
//
// The compose-screenshot plugin caps its output bitmap at roughly
// 33 MB ARGB (≈ 8 megapixels). With the default ~1.6x density, that
// caps useful content at ~5000 dp tall. The rich card naturally extends
// to ~5500–6000 dp, so it was clipping V · ACCOLADES and WITNESSED.
//
// Fix: set `device = "spec:width=1080px,height=Npx,dpi=160"` so the
// preview renders at density 1.0 (1 dp == 1 px). With density 1.0 the
// same 8-Mpx bitmap budget covers ~7400 dp of card height — generous
// margin for the worst-realistic rich case.
//
// Production rendering is unaffected by any of this — SanctumShareRenderer
// measures with MeasureSpec.UNSPECIFIED on the height axis and creates
// the bitmap at the measured height (no plugin involved).

@PreviewTest
@Preview(
    name = "Rich (Marti)",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardRichPreview() {
    Card(richSnapshot)
}

@PreviewTest
@Preview(
    name = "Sparse (Newcomer)",
    device = "spec:width=1080px,height=4500px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardSparsePreview() {
    Card(sparseSnapshot)
}

@PreviewTest
@Preview(
    name = "Max-name pathological",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardMaxNamePreview() {
    Card(maxNameSnapshot)
}

// ── G3.2 (Wider Measure) — 26-laurel max-earned card ─────────────────────────────────────
//
// Height budget: 11,500dp floor per G3.2 spec. Device matrix covers the Regent's
// primary visual-audit surfaces (TC44Grip portrait + landscape, Pixel Tablet portrait).
//
// Note on automated capture: the screenshot plugin renders at dpi=160 (density 1.0),
// so 11,500dp maps to 11,500px. The plugin's ~33MB ARGB bitmap budget supports up to
// ~8 megapixels at density 1.0; 1080px × 11,500px = ~12.4 MP, which exceeds the cap.
// Automated capture is DEFERRED — the previews below are correct for manual TC44Grip
// Regent-side verification. Automated capture requires either the 33MB cap to be raised
// in a future plugin update, or splitting into two fixtures at ≤7,400dp each.
// Filed as known gap; see Wider Measure G3.2.

@PreviewTest
@Preview(
    name = "Max-earned — TC44Grip portrait (840×1280)",
    device = "spec:width=840px,height=11500px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardMaxEarnedTc44GripPortraitPreview() {
    Card(maxEarnedSnapshot)
}

@PreviewTest
@Preview(
    name = "Max-earned — TC44Grip landscape (1280×840)",
    device = "spec:width=1280px,height=11500px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardMaxEarnedTc44GripLandscapePreview() {
    Card(maxEarnedSnapshot)
}

@PreviewTest
@Preview(
    name = "Max-earned — Pixel Tablet portrait (840×1280)",
    device = "spec:width=840px,height=11500px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardMaxEarnedPixelTabletPortraitPreview() {
    Card(maxEarnedSnapshot)
}

// ── Rite of the Dated Standard (G3.d) — Conferred-date suffix coverage ──────
//
// New fixtures exercising the post-rite `LaurelLine.conferredAt` parameter
// across listener (§V) and DAC (§III) surfaces. Pre-existing fixtures
// (richSnapshot / sparseSnapshot / maxNameSnapshot / maxEarnedSnapshot) are
// LEFT UNCHANGED — they continue to exercise the defaulted-empty cohort
// (silent-bare title+citation rendering for the null-conferred case).
//
// Five new previews:
//   * All-dated listener — every laurel carries a `conferredAt` value.
//   * All-undated listener — explicit null cohort (pre-Dated-Laurel listener).
//   * Mixed listener — realistic post-rite-rollout case (some dated, some null).
//   * All-dated DAC accolade — every per-DAC laurel carries a date.
//   * Mixed DAC accolade — First Bond (firstSeenTs-derived) + null priors.
//
// Reference epoch-ms anchors:
//   2025-08-14 UTC midnight = 1_755_129_600_000
//   2025-12-12 UTC midnight = 1_734_998_400_000
//   2026-01-22 UTC midnight = 1_737_504_000_000
//   2026-03-08 UTC midnight = 1_741_392_000_000
//   2026-04-19 UTC midnight = 1_745_020_800_000

private val datedListenerSnapshot = SanctumShareSnapshot(
    name = "Marti",
    issued = 1779321600L,
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 312.5,
        daysKindled = 247,
        tracksHeardWhole = 982,
        calendarStreakBest = 42,
        bpStreakCurrent = 6,
        bpStreakBest = 24,
        formatRows = listOf(
            SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 59.9),
            SanctumShareSnapshot.HistogramRow("DSD", 84.6, 27.1),
            SanctumShareSnapshot.HistogramRow("WAV", 28.0, 9.0),
            SanctumShareSnapshot.HistogramRow("MP3", 12.5, 4.0),
        ),
        fidelityRows = listOf(
            SanctumShareSnapshot.HistogramRow("Bit Perfect", 142.0, 45.4),
            SanctumShareSnapshot.HistogramRow("Source Matching", 98.4, 31.5),
            SanctumShareSnapshot.HistogramRow("Wide", 72.1, 23.1),
        ),
        topAlbums = listOf(
            "Selected Ambient Works Vol. II — Aphex Twin",
            "Music for Airports — Brian Eno",
        ),
        topArtists = listOf("Brian Eno", "Aphex Twin"),
        topTracks = listOf("Lichen — Aphex Twin", "1/1 — Brian Eno"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 187.4,
                laurels = listOf("Hallowed Vessel", "Pure Output"),
            ),
        ),
        laurels = listOf(
            "Magister of the Long Vigil",
            "Custos of the Unbroken Chain",
            "Adept of the Witnessed Audible",
            "Adjunct of the Sealed Witness",
            "Inheritor of the Bit Perfect Rite",
        ),
        // ALL dated — every laurel carries a conferral.
        laurelConferredAt = listOf(
            1734998400000L, // 2025-12-12
            1737504000000L, // 2026-01-22
            1741392000000L, // 2026-03-08
            1745020800000L, // 2026-04-19
            1755129600000L, // 2025-08-14
        ),
    ),
)

private val undatedListenerSnapshot = SanctumShareSnapshot(
    name = "Pre-Rite",
    issued = 1779321600L,
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 312.5,
        daysKindled = 247,
        tracksHeardWhole = 982,
        calendarStreakBest = 42,
        bpStreakCurrent = 6,
        bpStreakBest = 24,
        formatRows = listOf(SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 100.0)),
        fidelityRows = listOf(SanctumShareSnapshot.HistogramRow("Bit Perfect", 187.4, 100.0)),
        topAlbums = listOf("Music for Airports — Brian Eno"),
        topArtists = listOf("Brian Eno"),
        topTracks = listOf("1/1 — Brian Eno"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 187.4,
                laurels = emptyList(),
            ),
        ),
        laurels = listOf(
            "Magister of the Long Vigil",
            "Custos of the Unbroken Chain",
            "Adept of the Witnessed Audible",
        ),
        // ALL null — explicit pre-Dated-Laurel cohort. Renderer should drop
        // every "Conferred {date}" suffix line per G-Inv 1 null-cohort case.
        laurelConferredAt = listOf(null, null, null),
    ),
)

private val mixedListenerSnapshot = SanctumShareSnapshot(
    name = "Mixed",
    issued = 1779321600L,
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 312.5,
        daysKindled = 247,
        tracksHeardWhole = 982,
        calendarStreakBest = 42,
        bpStreakCurrent = 6,
        bpStreakBest = 24,
        formatRows = listOf(SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 100.0)),
        fidelityRows = listOf(SanctumShareSnapshot.HistogramRow("Bit Perfect", 187.4, 100.0)),
        topAlbums = listOf("Music for Airports — Brian Eno"),
        topArtists = listOf("Brian Eno"),
        topTracks = listOf("1/1 — Brian Eno"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 187.4,
                laurels = emptyList(),
            ),
        ),
        laurels = listOf(
            "Magister of the Long Vigil",
            "Custos of the Unbroken Chain",
            "Adept of the Witnessed Audible",
            "Adjunct of the Sealed Witness",
        ),
        // Mixed: positions 0, 2 dated; positions 1, 3 null.
        laurelConferredAt = listOf(
            1734998400000L, // 2025-12-12
            null,
            1741392000000L, // 2026-03-08
            null,
        ),
    ),
)

private val datedDacSnapshot = SanctumShareSnapshot(
    name = "Marti",
    issued = 1779321600L,
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 312.5,
        daysKindled = 247,
        tracksHeardWhole = 982,
        calendarStreakBest = 42,
        bpStreakCurrent = 6,
        bpStreakBest = 24,
        formatRows = listOf(SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 100.0)),
        fidelityRows = listOf(SanctumShareSnapshot.HistogramRow("Bit Perfect", 187.4, 100.0)),
        topAlbums = listOf("Music for Airports — Brian Eno"),
        topArtists = listOf("Brian Eno"),
        topTracks = listOf("1/1 — Brian Eno"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 187.4,
                laurels = listOf("Hallowed Vessel", "Pure Output", "Native Wire"),
                // ALL DAC laurels dated.
                laurelConferredAt = listOf(
                    1734998400000L,
                    1737504000000L,
                    1741392000000L,
                ),
            ),
        ),
        laurels = emptyList(),
    ),
)

private val mixedDacSnapshot = SanctumShareSnapshot(
    name = "Marti",
    issued = 1779321600L,
    stats = SanctumShareSnapshot.Stats(
        audibleHours = 312.5,
        daysKindled = 247,
        tracksHeardWhole = 982,
        calendarStreakBest = 42,
        bpStreakCurrent = 6,
        bpStreakBest = 24,
        formatRows = listOf(SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 100.0)),
        fidelityRows = listOf(SanctumShareSnapshot.HistogramRow("Bit Perfect", 187.4, 100.0)),
        topAlbums = listOf("Music for Airports — Brian Eno"),
        topArtists = listOf("Brian Eno"),
        topTracks = listOf("1/1 — Brian Eno"),
        hardware = listOf(
            SanctumShareSnapshot.DacEntry(
                name = "Topping E50",
                hours = 187.4,
                laurels = listOf("First Bond", "Hallowed Vessel", "Storm-Touched"),
                // First Bond dated (firstSeenTs-derived); Hallowed Vessel
                // dated; Storm-Touched null (pre-Dated-Laurel cohort).
                laurelConferredAt = listOf(
                    1730678400000L, // 2024-11-04 — First Bond from firstSeenTs
                    1737504000000L, // 2026-01-22 — Hallowed Vessel
                    null,           // Storm-Touched — pre-Dated-Laurel
                ),
            ),
        ),
        laurels = emptyList(),
    ),
)

@PreviewTest
@Preview(
    name = "Dated Standard — All-dated listener",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardDatedListenerAllDatedPreview() {
    Card(datedListenerSnapshot)
}

@PreviewTest
@Preview(
    name = "Dated Standard — All-undated listener",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardDatedListenerAllUndatedPreview() {
    Card(undatedListenerSnapshot)
}

@PreviewTest
@Preview(
    name = "Dated Standard — Mixed listener",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardDatedListenerMixedPreview() {
    Card(mixedListenerSnapshot)
}

@PreviewTest
@Preview(
    name = "Dated Standard — All-dated DAC",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardDatedDacAllDatedPreview() {
    Card(datedDacSnapshot)
}

@PreviewTest
@Preview(
    name = "Dated Standard — Mixed DAC",
    device = "spec:width=1080px,height=7400px,dpi=160",
    showBackground = true,
    backgroundColor = 0xFF050505,
)
@Composable
fun SanctumShareCardDatedDacMixedPreview() {
    Card(mixedDacSnapshot)
}

