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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [StatusBadge] — canonical read-only status capsule.
 *
 * Covers the required boundary matrix per `registry.M3`:
 *  - Active state labels ("DSP ACTIVE", "RESAMPLING") at `WarmWhiteAccent` (full color).
 *  - Inactive/off labels ("EQ OFF", "IDLE") at `DimWhite.copy(alpha = 0.4f)` (muted).
 *  - Read-only fidelity signal ("BIT PERFECT") at `WarmWhiteAccent`.
 *  - Rate-change label ("48000 → 96000 Hz") at `WarmWhiteAccent` — verifies long badge text.
 *  - Three screen-class buckets: Compact / Regular / Large.
 *
 * TA1 — What these previews test:
 *   The [StatusBadge] component at `ui/components/StatusBadge.kt` (TM-SB-001 extraction,
 *   Gate 6 P2 deferral closure). Verifies visual identity: transparent fill, outlined
 *   capsule border, `labelSmall` + `0.8.sp` letterSpacing, across representative labels
 *   and all screen-class buckets.
 *
 * TA2 — User-observable behavior protected:
 *   - Status badges render with correct outline alpha and text color at all buckets —
 *     no truncation of typical DSP status labels (registry.M3).
 *   - Capsule border is 1dp at `color.copy(alpha=0.3f)`; fill is transparent — dark
 *     cockpit aesthetic preserved.
 *   - `RoundedCornerShape(12.dp)` renders as a symmetric capsule — not a rectangle,
 *     not an over-rounded pill.
 *   - Active badges (`WarmWhiteAccent`) read as prominent; inactive badges (`DimWhite @
 *     0.4f`) read as muted — legibility distinction maintained.
 *   - Long rate-change label fits within its capsule without truncation or overflow.
 *   - StatusBadge is no longer defined locally in `EqDialogs.kt`; cross-imports from
 *     `ResamplerSubSection.kt` and `ConvolverSubSection.kt` resolved to `ui.components`.
 *
 * TA3 — Semantics preserved:
 *   - `registry.M3` StatusBadge canonical form (outlined capsule, distinct from
 *     `registry.M2` MarkerPill which uses filled tinted background).
 *   - `registry.C1` — `WarmWhiteAccent` (text category) for active status; `DimWhite`
 *     (text category, secondary/disabled) for inactive status.
 *   - Sub-bucket sentinels: `RoundedCornerShape(12.dp)` capsule radius (bucket-invariant
 *     visual form), `horizontal=8.dp` + `vertical=2.dp` inset (micro-padding sentinels).
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Active EQ row: DSP ACTIVE / EQ OFF / BIT PERFECT — Compact ───────────────

@PreviewTest
@Preview(name = "StatusBadge — EQ row active — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun StatusBadgeEqRowCompact() {
    StatusBadgeEqRowScaffold(VoxDimensions.from(320, 600))
}

// ── Active EQ row — Regular ───────────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — EQ row active — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun StatusBadgeEqRowRegular() {
    StatusBadgeEqRowScaffold(VoxDimensions.from(390, 844))
}

// ── Active EQ row — Large ─────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — EQ row active — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun StatusBadgeEqRowLarge() {
    StatusBadgeEqRowScaffold(VoxDimensions.from(430, 932))
}

// ── Resampler status: RESAMPLING + rate + mode — Compact ──────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Resampler active — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun StatusBadgeResamplerCompact() {
    StatusBadgeResamplerScaffold(VoxDimensions.from(320, 600))
}

// ── Resampler status — Regular ────────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Resampler active — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun StatusBadgeResamplerRegular() {
    StatusBadgeResamplerScaffold(VoxDimensions.from(390, 844))
}

// ── Resampler status — Large ──────────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Resampler active — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun StatusBadgeResamplerLarge() {
    StatusBadgeResamplerScaffold(VoxDimensions.from(430, 932))
}

// ── Idle / inactive row — Compact ─────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Idle inactive — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun StatusBadgeIdleCompact() {
    StatusBadgeIdleScaffold(VoxDimensions.from(320, 600))
}

// ── Idle / inactive row — Regular ─────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Idle inactive — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun StatusBadgeIdleRegular() {
    StatusBadgeIdleScaffold(VoxDimensions.from(390, 844))
}

// ── Idle / inactive row — Large ───────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Idle inactive — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun StatusBadgeIdleLarge() {
    StatusBadgeIdleScaffold(VoxDimensions.from(430, 932))
}

// ── Long rate-change label — Compact (stress-tests capsule width) ─────────────

@PreviewTest
@Preview(name = "StatusBadge — Long rate label — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun StatusBadgeLongRateCompact() {
    StatusBadgeLongRateScaffold(VoxDimensions.from(320, 600))
}

// ── Long rate-change label — Regular ──────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Long rate label — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun StatusBadgeLongRateRegular() {
    StatusBadgeLongRateScaffold(VoxDimensions.from(390, 844))
}

// ── Long rate-change label — Large ────────────────────────────────────────────

@PreviewTest
@Preview(name = "StatusBadge — Long rate label — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun StatusBadgeLongRateLarge() {
    StatusBadgeLongRateScaffold(VoxDimensions.from(430, 932))
}

// ── Shared scaffolds ──────────────────────────────────────────────────────────

@Composable
private fun StatusBadgeEqRowScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                // Mirrors EqDialogs active-status row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(dims.spacerXs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge("DSP ACTIVE", WarmWhiteAccent)
                    StatusBadge("EQ OFF", DimWhite.copy(alpha = 0.4f))
                    StatusBadge("BIT PERFECT", WarmWhiteAccent)
                }
            }
        }
    }
}

@Composable
private fun StatusBadgeResamplerScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                // Mirrors ResamplerSubSection active-resampling badges
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(dims.spacerXs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge("RESAMPLING", WarmWhiteAccent)
                    StatusBadge("LINEAR PHASE", WarmWhiteAccent)
                }
            }
        }
    }
}

@Composable
private fun StatusBadgeIdleScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(dims.spacerSm),
                ) {
                    // Idle resampler
                    StatusBadge("IDLE", DimWhite.copy(alpha = 0.4f))
                    // Rate-matched (no conversion needed)
                    StatusBadge("RATE MATCHED", DimWhite.copy(alpha = 0.4f))
                    // Disabled convolver
                    StatusBadge("DISABLED", DimWhite.copy(alpha = 0.4f))
                }
            }
        }
    }
}

@Composable
private fun StatusBadgeLongRateScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                // Rate-change badge — longest typical label in the app for StatusBadge.
                // Verifies capsule renders without overflow at the narrowest bucket.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(dims.spacerXs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge("44100 → 96000 Hz", WarmWhiteAccent)
                    StatusBadge("RESAMPLING", WarmWhiteAccent)
                }
            }
        }
    }
}
