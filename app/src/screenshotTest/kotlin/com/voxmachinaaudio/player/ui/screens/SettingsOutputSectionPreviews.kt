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

import com.voxmachinaaudio.player.ui.util.SYSTEM_INSET_DP_3BUTTON

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.heretical.route.HereticalUsbRoute // relocated G-B
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Rite of the Mirrored Sections §G1 — Settings Output column previews.
 *
 * Attests the unified DVC pattern and the HVC-above-DVC stacking order under
 * `hvcPresent` toggle. Renders the full [SettingsScreen] with mock parameters
 * so the actual Output column composition (DVC CollapsibleSection +
 * `if (hvcPresent) HvcSection` block) is exercised end-to-end.
 *
 * **Scope (per campaign doc):** enough coverage to attest section stacking
 * (HVC above DVC when present; DVC at legacy position when absent) and
 * collapsed-by-default posture at both `hvcPresent` branches. Not a
 * multi-screen-class matrix for every combination — one screen-class bucket
 * per branch is sufficient for invariant attestation. The unified DVC
 * pattern itself (volume + balance + nested RG inside one CollapsibleSection)
 * is exercised by both previews.
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest`
 * Output: `app/build/outputs/screenshotTest-results/preview/debug/rendered/...`
 */
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported below), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move.

// ── HVC present — HVC above DVC ─────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Mirrored Sections — HVC present (Regular 390×844)",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun MirroredSectionsHvcPresent() {
    SettingsOutputPreview(widthDp = 390, heightDp = 844, hvcPresent = true)
}

// ── HVC absent — DVC at legacy position ─────────────────────────────────────

@PreviewTest
@Preview(
    name = "Mirrored Sections — HVC absent (Regular 390×844)",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun MirroredSectionsHvcAbsent() {
    SettingsOutputPreview(widthDp = 390, heightDp = 844, hvcPresent = false)
}

// ── Compact — HVC present, narrower viewport regression ─────────────────────

@PreviewTest
@Preview(
    name = "Mirrored Sections — HVC present (Compact 355×740)",
    widthDp = 355,
    heightDp = 740 - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun MirroredSectionsHvcPresentCompact() {
    SettingsOutputPreview(widthDp = 355, heightDp = 740, hvcPresent = true)
}

// ── Heretical — RG subsection visible ────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Heretical Policy — RG subsection (Regular 390×844)",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun HereticalPolicyRgSubsection() {
    HereticalOutputPreview(widthDp = 390, heightDp = 844)
}

// ── DVC end-of-track greyout baselines (Rite of the Steady Threshold G1) ────
//
// Pixel-identity proof per G1 gate spec (Geometricus P1): two baselines that
// exercise the `dvcEndOfTrackGreyout` derivedStateOf predicate inside DvcSection.
// A wrong derivedStateOf predicate would produce an incorrect greyout state that
// renders differently from the baseline — the structural contract test confirms
// the type, only a rendered baseline catches a wrong threshold comparison.

@PreviewTest
@Preview(
    name = "DVC Greyout Active — ~1.5s remaining, switch disabled (Regular 390×844)",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun DvcGreyoutActive() {
    // isSessionActive=true, positionMs≈118_500L, durationMs=120_000L → remaining≈1500ms → greyout ON
    SettingsOutputPreview(
        widthDp = 390,
        heightDp = 844,
        hvcPresent = false,
        isSessionActive = true,
        positionMs = 118_500L,
        durationMs = 120_000L,
        digitalVolumeEnabled = true,
        onDigitalVolumeEnabledChanged = {},
    )
}

@PreviewTest
@Preview(
    name = "DVC Greyout Inactive — full session, switch enabled (Regular 390×844)",
    widthDp = 390,
    heightDp = 844 - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun DvcGreyoutInactive() {
    // isSessionActive=true, positionMs=0L, durationMs=120_000L → remaining=120_000ms → greyout OFF
    SettingsOutputPreview(
        widthDp = 390,
        heightDp = 844,
        hvcPresent = false,
        isSessionActive = true,
        positionMs = 0L,
        durationMs = 120_000L,
        digitalVolumeEnabled = true,
        onDigitalVolumeEnabledChanged = {},
    )
}

// ── Shared preview body ─────────────────────────────────────────────────────

/**
 * Render the full [SettingsScreen] with mock parameters. The unified DVC
 * CollapsibleSection and the `if (hvcPresent) HvcSection` block live around
 * line 585 of SettingsScreen.kt and are exercised by both branches of the
 * [hvcPresent] flag.
 *
 * Rite of the Steady Threshold G1: [positionMs], [durationMs], and
 * [isSessionActive] are now [StateFlow] params on [SettingsScreen].
 * The preview helper wraps the scalar values in [MutableStateFlow] so
 * existing callsites remain concise.
 *
 * [digitalVolumeEnabled] and [onDigitalVolumeEnabledChanged] can be overridden
 * to exercise the DVC greyout baselines.
 */
@Composable
private fun SettingsOutputPreview(
    widthDp: Int,
    heightDp: Int,
    hvcPresent: Boolean,
    isSessionActive: Boolean = false,
    positionMs: Long = 0L,
    durationMs: Long = 0L,
    digitalVolumeEnabled: Boolean = false,
    onDigitalVolumeEnabledChanged: ((Boolean) -> Unit)? = null,
) {
    val voxDims = VoxDimensions.from(widthDp, heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides voxDims,
            LocalDensity provides LocalDensity.current,
        ) {
            // SettingsScreen owns its own scrollable Column + voxDims padding internally;
            // the preview wrapper is just a MatteBlack background Box, no nested scroll
            // and no double-padding (closed Juris P2 / Geometricus advisory).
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
                        isBatteryOptimized = true,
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
                        digitalVolumeEnabled = digitalVolumeEnabled,
                        onDigitalVolumeEnabledChanged = onDigitalVolumeEnabledChanged,
                        positionMs = MutableStateFlow(positionMs),
                        durationMs = MutableStateFlow(durationMs),
                        isSessionActive = MutableStateFlow(isSessionActive),
                        digitalVolumeLevel = 80,
                        onDigitalVolumeLevelChanged = {},
                        channelBalanceLeftDb = 0f,
                        channelBalanceRightDb = 0f,
                        onChannelBalanceChanged = { _, _ -> },
                        replayGainEnabled = false,
                        onReplayGainEnabledChanged = {},
                        rgSink = RgSink.DISABLED,
                        onRgSinkChanged = {},
                        hvcPresent = hvcPresent,
                        hvcVolumeDb = -20f,
                        onHvcVolumeDbChanged = {},
                        hvcBalanceLeftDb = 0f,
                        hvcBalanceRightDb = 0f,
                        onHvcBalanceChanged = { _, _ -> },
                        hvcCapabilitySupportsHardwareBalance = true,
                )
            }
        }
    }
}

/**
 * Render [SettingsScreen] under HERETICAL policy so the new RG subsection
 * (toggle + Track/Album mode picker) is exercised in the Output picker column.
 * replayGainEnabled=true and replayGainMode=TRACK ensure the subsection renders
 * in its interactive, enabled state. Wayward Rite — Heretical RG surface.
 */
@Composable
private fun HereticalOutputPreview(widthDp: Int, heightDp: Int) {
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
                        currentPolicy = FidelityPolicy.HERETICAL,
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
                        replayGainEnabled = true,
                        onReplayGainEnabledChanged = {},
                        replayGainMode = ReplayGainMode.TRACK,
                        onReplayGainModeChanged = {},
                        rgSink = RgSink.DISABLED,
                        onRgSinkChanged = {},
                        hvcPresent = false,
                        hvcVolumeDb = -20f,
                        onHvcVolumeDbChanged = {},
                        hvcBalanceLeftDb = 0f,
                        hvcBalanceRightDb = 0f,
                        onHvcBalanceChanged = { _, _ -> },
                        hvcCapabilitySupportsHardwareBalance = false,
                        hereticalRoutes = MutableStateFlow(emptyList()),
                        // Wayward Rite: sample USB row so the picker renders with a USB device visible.
                        hereticalUsbRoutes = MutableStateFlow(listOf(
                            HereticalUsbRoute(deviceId = 42, productName = "TOPPING E30 II"),
                        )),
                )
            }
        }
    }
}
