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

package com.voxmachinaaudio.player.ui.augury

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.ui.augury.components.AuguryCard
import com.voxmachinaaudio.player.ui.augury.components.SubThresholdFooter
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import java.time.LocalDate

/**
 * Screenshot-test previews for the Augury card components (§12 Gate 5, §10.1/§10.2).
 *
 * Coverage matrix:
 *  - Sub-threshold state (BitPerfect + footer only) — Compact / Regular / Tablet.
 *  - Single card nominal state — Regular phone.
 *  - Stale card state (subtle dim + badge) — Regular phone.
 *  - Continuous affordance fired — Regular phone.
 *  - Long interpolated title (composer) — tests marquee trigger — Regular phone.
 *  - 8-card fully-populated state (all cards, priority order) — Regular phone.
 *
 * TA1 — Components tested: [AuguryCard], [SubThresholdFooter].
 * TA2 — User-observable behaviors:
 *   - Sub-threshold footer renders gray, no card chrome, no gamification.
 *   - Card title marquees on long composer/genre/vibe strings.
 *   - Stale card is visually dimmed with "Engine reading" badge.
 *   - Continuous affordance shows "One spec, edge to edge." under title.
 *   - 8-card state renders in correct priority order without gaps.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Sub-threshold — Compact ───────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AugurySubThreshold — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun AugurySubThresholdCompact() {
    SubThresholdScaffold(VoxDimensions.from(320, 600))
}

// ── Sub-threshold — Regular ───────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AugurySubThreshold — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun AugurySubThresholdRegular() {
    SubThresholdScaffold(VoxDimensions.from(390, 844))
}

// ── Sub-threshold — Tablet 600dp ─────────────────────────────────────────────

@PreviewTest
@Preview(name = "AugurySubThreshold — Tablet 600×200", widthDp = 600, heightDp = 200)
@Composable
private fun AugurySubThresholdTablet600() {
    SubThresholdScaffold(VoxDimensions.from(600, 1024))
}

// ── Single card — Regular ─────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AuguryCard — Nominal Regular 390×300", widthDp = 390, heightDp = 300)
@Composable
private fun AuguryCardNominalRegular() {
    SingleCardScaffold(
        dims = VoxDimensions.from(390, 844),
        card = makeFatedCard(),
    )
}

// ── Stale card — Regular ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AuguryCard — Stale Regular 390×300", widthDp = 390, heightDp = 300)
@Composable
private fun AuguryCardStaleRegular() {
    SingleCardScaffold(
        dims = VoxDimensions.from(390, 844),
        card = makeStaleCard(),
    )
}

// ── Continuous affordance — Regular ──────────────────────────────────────────

@PreviewTest
@Preview(name = "AuguryCard — Continuous Regular 390×300", widthDp = 390, heightDp = 300)
@Composable
private fun AuguryCardContinuousRegular() {
    SingleCardScaffold(
        dims = VoxDimensions.from(390, 844),
        card = makeContinuousCard(),
    )
}

// ── Long title (composer) — Regular — marquee trigger ────────────────────────

@PreviewTest
@Preview(name = "AuguryCard — LongTitle Regular 390×300", widthDp = 390, heightDp = 300)
@Composable
private fun AuguryCardLongTitleRegular() {
    SingleCardScaffold(
        dims = VoxDimensions.from(390, 844),
        card = makeLongTitleCard(),
    )
}

// ── Long title — Compact ─────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AuguryCard — LongTitle Compact 320×300", widthDp = 320, heightDp = 300)
@Composable
private fun AuguryCardLongTitleCompact() {
    SingleCardScaffold(
        dims = VoxDimensions.from(320, 600),
        card = makeLongTitleCard(),
    )
}

// ── Fully-populated 8-card state — Regular ───────────────────────────────────

@PreviewTest
@Preview(name = "AuguryShelf — 8 cards Regular 390×1400", widthDp = 390, heightDp = 1400)
@Composable
private fun AuguryShelf8CardsRegular() {
    EightCardScaffold(VoxDimensions.from(390, 844))
}

// ── Fully-populated 8-card state — Tablet 600dp ──────────────────────────────

@PreviewTest
@Preview(name = "AuguryShelf — 8 cards Tablet 600×1400", widthDp = 600, heightDp = 1400)
@Composable
private fun AuguryShelf8CardsTablet600() {
    EightCardScaffold(VoxDimensions.from(600, 1024))
}

// ── Shared scaffolds ──────────────────────────────────────────────────────────

@Composable
private fun SubThresholdScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.horizontalPadding),
            ) {
                SubThresholdFooter()
            }
        }
    }
}

@Composable
private fun SingleCardScaffold(dims: VoxDimensions, card: AuguryCardRenderState) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.horizontalPadding),
            ) {
                AuguryCard(
                    cardState = card,
                    onTap = {},
                    onPlay = {},
                    onShuffle = {},
                )
            }
        }
    }
}

@Composable
private fun EightCardScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MatteBlack)
                    .padding(dims.horizontalPadding),
            ) {
                listOf(
                    makeChunkVibeCard(),
                    makeAntiphonCard(),
                    makeFatedCard(),
                    makeFromSameShelfCard(),
                    makeByTheSameHandCard(),
                    makeLapsedBelovedCard(),
                    makeForgesWagerCard(),
                    makeGenreCodexCard(),
                ).forEach { card ->
                    Spacer(modifier = Modifier.height(dims.spacerSm))
                    AuguryCard(
                        cardState = card,
                        onTap = {},
                        onPlay = {},
                        onShuffle = {},
                    )
                }
            }
        }
    }
}

// ---- Preview data factories (using only editorial accessors — no inline strings) ----

// G5 Veritas: AuguryCardRenderState constructor updated to include explanation field
// and reordered (slug, dayKey, firstRenderDayKey, title, subtitle, explanation, ...).

private fun makeFatedCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.THE_FATED,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.THE_FATED_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.theFated.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.theFated.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 67,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeStaleCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.LAPSED_BELOVEDS,
    dayKey = LocalDate.now().minusDays(1).toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.LAPSED_BELOVEDS_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.lapsedBeloveds.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.lapsedBeloveds.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 42,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = true,
    wagerModeBySongId = null,
)

private fun makeContinuousCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.FROM_SAME_SHELF,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.FROM_SAME_SHELF_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.fromSameShelf.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.fromSameShelf.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 28,
    songIds = emptyList(),
    continuousAffordance = true,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeLongTitleCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.BY_THE_SAME_HAND,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.BY_THE_SAME_HAND_TITLE +
        ": Ralph Vaughan Williams",
    subtitle = RediscoveryAuguryCopy.CardSubtitles.byTheSameHand.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.byTheSameHand.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 23,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeChunkVibeCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.CHUNK_VIBE,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.CHUNK_VIBE_TITLE_PLACEHOLDER,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.chunkVibe.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.chunkVibe.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 100,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeAntiphonCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.THE_ANTIPHON,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.THE_ANTIPHON_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.theAntiphon.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.theAntiphon.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 100,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeByTheSameHandCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.BY_THE_SAME_HAND,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.BY_THE_SAME_HAND_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.byTheSameHand.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.byTheSameHand.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 15,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeFromSameShelfCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.FROM_SAME_SHELF,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.FROM_SAME_SHELF_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.fromSameShelf.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.fromSameShelf.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 67,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeLapsedBelovedCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.LAPSED_BELOVEDS,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.LAPSED_BELOVEDS_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.lapsedBeloveds.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.lapsedBeloveds.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 33,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeForgesWagerCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.THE_FORGES_WAGER,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.THE_FORGES_WAGER_TITLE,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.theForgesWagerModeB.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.theForgesWager.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 20,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)

private fun makeGenreCodexCard() = AuguryCardRenderState(
    slug = AuguryShelfSlugs.THE_GENRE_CODEX,
    dayKey = LocalDate.now().toString(),
    firstRenderDayKey = null,
    title = RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_TITLE_PREFIX +
        "Krautrock" + RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_TITLE_SUFFIX,
    subtitle = RediscoveryAuguryCopy.CardSubtitles.theGenreCodex.firstOrNull() ?: "",
    explanation = RediscoveryAuguryCopy.CardExplanations.theGenreCodex.firstOrNull() ?: "",
    closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
    trackCount = 55,
    songIds = emptyList(),
    continuousAffordance = false,
    isStale = false,
    wagerModeBySongId = null,
)
