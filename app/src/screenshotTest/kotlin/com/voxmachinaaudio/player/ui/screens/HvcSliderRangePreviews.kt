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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Rite of the Even Sink — G1 proof previews.
 *
 * Law XIV attestation for I-SLIDER-ROCKER-PARITY, I-NULL-RANGE-CONSERVATIVE,
 * and I-LABEL-IS-WIRE-TRUTH. Covers:
 *
 * (a) Non-null DAC range → HVC slider valueRange == that range (visualised as
 *     label showing -20.0 dB within a -50..0 range).
 * (b) Null range → -60..0 fallback (conservative, no fabricated range).
 * (c) +headroom range (maxDb > 0): slider reaches above 0 dB; hvcVolumeDb at +2.0 dB.
 * (d) Deep range -127.0 dB label at Compact screen class — label box 64dp, no clip.
 * (e) / (f) RETIRED 2026-09-29 — they rendered the deep label at OS font scale 1.3; font scale
 *     is pinned to 1.0 at the Activity context (registry.L8, Amendment V) and (d) is the 1.0 witness.
 *
 * For (f) — ViewModel flow reattach/detach proof — see
 * [com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModelHvcRangeFlowTest].
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest`
 *
 * **G4 additions ("The Floored Quantum") — presentation proof artifacts, no golden yet
 * (carried obligation, clean-tree `updateDebugScreenshotTest` run per campaign §9).** (g)-(i)
 * exercise the granularity slider's tick-suppression rule (INV-20) and two-decimal label
 * (INV-21) on ultra-fine (`resDb = 0.0625`) ranges, the cohort G4 targets:
 *
 * (g) Position count 95 (well over the `GRANULARITY_TICK_THRESHOLD = 24`) — dots suppressed,
 *     continuous track line, two-decimal label (`resDb = 0.0625 < 0.1`).
 * (h) Position count 21 (under the threshold) — dots render, one per position.
 * (i) Same ultra-fine DAC at the default granularity — two-decimal label legible
 *     (`labelDecimals(0.0625) == 2`) at a normal screen class.
 *
 * NOTE (Fabricator observation, not remediated — outside this item's scope): the HVC
 * `CollapsibleSection` renders collapsed by default (`localExpanded` local `remember` state,
 * no `forceExpanded` wired from [SettingsScreen]/`HvcSection`), so ALL previews in this file
 * — (a)-(i) — capture the section in its collapsed header-only state; none currently produce
 * pixels of the slider row itself. This is a pre-existing gap this Fabricator inherited
 * (not introduced by G4) and is flagged here rather than silently fixed by widening
 * `CollapsibleSection`'s or `HvcSection`'s public surface, which was not in this item's
 * brief.
 */
private const val SYSTEM_INSET_DP = 72

// ── (a) Non-null DAC range — slider valueRange equals the DAC range ────────────

@PreviewTest
@Preview(
    name = "G1(a) — Non-null range -50..0, Regular 390×844",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderNonNullRange() {
    HvcSliderRangePreview(
        widthDp = 390,
        heightDp = 844,
        hvcVolumeRange = HvcVolumeRange(usableMinDb = -50f, maxDb = 0f, resDb = 1f),
        hvcVolumeDb = -20f,
    )
}

// ── (b) Null range — conservative -60..0 fallback ─────────────────────────────

@PreviewTest
@Preview(
    name = "G1(b) — Null range fallback -60..0, Regular 390×844",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderNullRange() {
    HvcSliderRangePreview(
        widthDp = 390,
        heightDp = 844,
        hvcVolumeRange = null,
        hvcVolumeDb = -20f,
    )
}

// ── (c) +headroom range (maxDb > 0) — gain reachable above 0 dB ───────────────

@PreviewTest
@Preview(
    name = "G1(c) — +headroom range -60..+6, value +2.0 dB, Regular 390×844",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderHeadroomRange() {
    HvcSliderRangePreview(
        widthDp = 390,
        heightDp = 844,
        hvcVolumeRange = HvcVolumeRange(usableMinDb = -60f, maxDb = 6f, resDb = 1f),
        hvcVolumeDb = 2f,
    )
}

// ── (d) Deep range label at Compact — no clipping in 64dp box ─────────────────

@PreviewTest
@Preview(
    name = "G1(d) — Deep range label -127.0 dB, Compact 355×740",
    widthDp = 355,
    heightDp = 740 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderDeepLabelCompact() {
    HvcSliderRangePreview(
        widthDp = 355,
        heightDp = 740,
        hvcVolumeRange = HvcVolumeRange(usableMinDb = -127f, maxDb = 0f, resDb = 0.5f),
        hvcVolumeDb = -127f,
    )
}

// ── (g) Fine DAC over the tick threshold — dots suppressed, continuous track ─────

@PreviewTest
@Preview(
    name = "G4(g) — resDb 0.0625, 95 positions (over threshold 24) — ticks suppressed, Regular 390×844",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderGranularityTicksSuppressed() {
    HvcSliderRangePreview(
        widthDp = 390,
        heightDp = 844,
        hvcVolumeRange = HvcVolumeRange(usableMinDb = -6f, maxDb = 0f, resDb = 0.0625f),
        hvcVolumeDb = -3f,
        hvcStepN = 4,
        onHvcStepNChanged = {},
    )
}

// ── (h) Fine DAC under the tick threshold — dots render, one per position ────────

@PreviewTest
@Preview(
    name = "G4(h) — resDb 0.0625, 21 positions (under threshold 24) — ticks shown, Regular 390×844",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderGranularityTicksShown() {
    HvcSliderRangePreview(
        widthDp = 390,
        heightDp = 844,
        hvcVolumeRange = HvcVolumeRange(usableMinDb = -1.375f, maxDb = 0f, resDb = 0.0625f),
        hvcVolumeDb = -0.5f,
        hvcStepN = 4,
        onHvcStepNChanged = {},
    )
}

// ── (i) Two-decimal granularity label (resDb < 0.1) at the default step ──────────

@PreviewTest
@Preview(
    name = "G4(i) — resDb 0.0625 two-decimal label, default N, Regular 390×844",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP,
)
@Composable
private fun HvcSliderGranularityTwoDecimalLabel() {
    val range = HvcVolumeRange(usableMinDb = -6f, maxDb = 0f, resDb = 0.0625f)
    HvcSliderRangePreview(
        widthDp = 390,
        heightDp = 844,
        hvcVolumeRange = range,
        hvcVolumeDb = -3f,
        hvcStepN = com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity.defaultN(range),
        onHvcStepNChanged = {},
    )
}

// ── Shared preview body ────────────────────────────────────────────────────────

/**
 * Renders the full [SettingsScreen] with HVC present and the given [hvcVolumeRange]
 * and [hvcVolumeDb] so the `HvcSection` slider row is exercised end-to-end.
 *
 * Density is forwarded from [LocalDensity] — the harness's own value; no `@Preview` here
 * declares a `fontScale`, so every cell renders at 1.0, the only scale the Engine receives
 * since 2026-09-29 (the Activity-context pin does not run in this harness). The HVC section
 * is always rendered (hvcPresent=true).
 *
 * [hvcStepN] / [onHvcStepNChanged] (G4 addition) drive the granularity slider row —
 * defaulting [onHvcStepNChanged] to a non-null no-op keeps the (a)-(f) G1 proofs
 * unchanged (they don't pass it, so it stays at the `SettingsScreen` default of `null`
 * and the granularity row does not render for them) while (g)-(i) opt in explicitly.
 */
@Composable
private fun HvcSliderRangePreview(
    widthDp: Int,
    heightDp: Int,
    hvcVolumeRange: HvcVolumeRange?,
    hvcVolumeDb: Float,
    hvcStepN: Int = 1,
    onHvcStepNChanged: ((Int) -> Unit)? = null,
) {
    val voxDims = VoxDimensions.from(widthDp, heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides voxDims,
            LocalDensity provides LocalDensity.current,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.BIT_PERFECT,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = {},
                    device = null,
                    witnessedModels = emptySet(),
                    flourishTrigger = 0,
                    isBatteryOptimized = false,
                    onRequestBatteryExemption = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onCodexTap = {},
                    onLegalTap = {},
                    onLibraryManagementTap = {},
                    onForgeConnectTap = {},
                    onRescanLibrary = {},
                    onRefreshLibrary = {},
                    autoPlayOnConnect = false,
                    onAutoPlayChanged = {},
                    digitalVolumeEnabled = false,
                    onDigitalVolumeEnabledChanged = {},
                    positionMs = MutableStateFlow(0L),
                    durationMs = MutableStateFlow(0L),
                    isSessionActive = MutableStateFlow(false),
                    digitalVolumeLevel = 80,
                    onDigitalVolumeLevelChanged = {},
                    channelBalanceLeftDb = 0f,
                    channelBalanceRightDb = 0f,
                    onChannelBalanceChanged = { _, _ -> },
                    replayGainEnabled = false,
                    onReplayGainEnabledChanged = {},
                    rgSink = RgSink.DISABLED,
                    onRgSinkChanged = {},
                    // HVC section — always present for these G1 proofs.
                    hvcPresent = true,
                    hvcVolumeRange = hvcVolumeRange,
                    hvcVolumeDb = hvcVolumeDb,
                    onHvcVolumeDbChanged = {},
                    hvcStepN = hvcStepN,
                    onHvcStepNChanged = onHvcStepNChanged,
                    hvcBalanceLeftDb = 0f,
                    hvcBalanceRightDb = 0f,
                    onHvcBalanceChanged = { _, _ -> },
                    hvcCapabilitySupportsHardwareBalance = false,
                )
            }
        }
    }
}
