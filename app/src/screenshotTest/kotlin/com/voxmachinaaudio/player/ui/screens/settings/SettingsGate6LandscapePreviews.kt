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

package com.voxmachinaaudio.player.ui.screens.settings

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
import com.voxmachinaaudio.player.audio.scrobble.ScrobblingSettingsState
import com.voxmachinaaudio.player.audio.scrobble.ServiceAuthState
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.ui.screens.SettingsScreen
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Twin Naves Gate 6, Phase 2 — landscape two-pane golden lock.
 *
 * Fixture idiom follows [SettingsPreGate6Previews]'s `SettingsPreGate6PreviewHost`
 * exactly (real production [SettingsScreen], [VoxMachinaSecundusTheme] +
 * [CompositionLocalProvider]-supplied [VoxDimensions], `MatteBlack` background) —
 * the only deltas are the canvas (1280×800, the campaign's canonical flagship
 * tablet-landscape frame per `memory/archive/landscape_renders/`) and the
 * [VoxOrientation.Landscape] tag on the supplied [VoxDimensions], which is what
 * drives [SettingsScreen]'s `if (voxDims.orientation == VoxOrientation.Landscape)`
 * branch into the [com.voxmachinaaudio.player.ui.layout.TwoPaneHost] path.
 *
 * `SYSTEM_INSET_DP_3BUTTON` / `TAB_L_W` / `TAB_L_H` mirror
 * `DspSubTabsPreGate5Previews.kt`'s landscape fixture constants verbatim (same
 * 3-button nav-bar inset convention on the same flagship canvas).
 *
 * Two previews (both fixture-varied, both a natural "scrolled-top" render — no
 * preview here manufactures a mid-scroll offset) witness both panes'
 * content per the Gate 6 Phase 2 goldens deliverable:
 *  - [SettingsGate6LandscapeDefault] — cold-start default: LEFT pane top shows
 *    PLAYBACK (fidelity chain); RIGHT pane top shows LIBRARY (ancillary).
 *  - [SettingsGate6LandscapeActiveState] — HVC present + RG/heretical route
 *    active (fidelity chain detail) alongside Scrobbling connected (ancillary
 *    detail) — a richer fixture state on both panes simultaneously, mirroring
 *    the OUTPUT + SCROBBLING pre-Gate6 spotlight combination.
 *  - [SettingsGate6LandscapeBatteryBanner] — Geometricus P2-1 pixel witness:
 *    `isBatteryOptimized = true` with default state otherwise, judging the
 *    full-width-banner-above-panes layout and the parity-corrected banner
 *    padding (top-only inset, no bottom — see [SettingsScreen]'s landscape
 *    branch).
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest` / `:app:validateDebugScreenshotTest`
 * — per the §15b golden-drift protocol (move the Carnage file aside first).
 */
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported below), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move.
private const val TAB_L_W = 1280
private const val TAB_L_H = 800 - SYSTEM_INSET_DP_3BUTTON

@Composable
private fun SettingsGate6LandscapePreviewHost(
    currentPolicy: FidelityPolicy = FidelityPolicy.BIT_PERFECT,
    hvcPresent: Boolean = false,
    digitalVolumeEnabled: Boolean = false,
    replayGainEnabled: Boolean = false,
    keepScreenOn: Boolean = false,
    hereticalRouteSelectionFlow: MutableStateFlow<HereticalRouteSelection> =
        MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
    scrobblingState: ScrobblingSettingsState = ScrobblingSettingsState(),
    isBatteryOptimized: Boolean = false,
) {
    val voxDims = VoxDimensions.from(
        widthDp = TAB_L_W,
        heightDp = 800,
        orientation = VoxOrientation.Landscape,
    )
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
                    currentPolicy = currentPolicy,
                    onPolicyChanged = {},
                    keepScreenOn = keepScreenOn,
                    onKeepScreenOnChanged = {},
                    device = null,
                    witnessedModels = emptySet(),
                    flourishTrigger = 0,
                    isBatteryOptimized = isBatteryOptimized,
                    onRequestBatteryExemption = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onCodexTap = {},
                    onHeretikaTap = {},
                    onLegalTap = {},
                    onLibraryManagementTap = {},
                    onForgeConnectTap = {},
                    onRescanLibrary = {},
                    onRefreshLibrary = {},
                    isRefreshEnabled = true,
                    isRescanEnabled = true,
                    autoPlayOnConnect = false,
                    onAutoPlayChanged = {},
                    digitalVolumeEnabled = digitalVolumeEnabled,
                    onDigitalVolumeEnabledChanged = {},
                    positionMs = MutableStateFlow(0L),
                    durationMs = MutableStateFlow(0L),
                    isSessionActive = MutableStateFlow(false),
                    digitalVolumeLevel = 80,
                    onDigitalVolumeLevelChanged = {},
                    channelBalanceLeftDb = 0f,
                    channelBalanceRightDb = 0f,
                    onChannelBalanceChanged = { _, _ -> },
                    replayGainEnabled = replayGainEnabled,
                    onReplayGainEnabledChanged = {},
                    replayGainMode = ReplayGainMode.TRACK,
                    onReplayGainModeChanged = {},
                    rgSink = RgSink.DISABLED,
                    onRgSinkChanged = {},
                    hvcPresent = hvcPresent,
                    hvcVolumeDb = -20f,
                    onHvcVolumeDbChanged = {},
                    hvcBalanceLeftDb = 0f,
                    hvcBalanceRightDb = 0f,
                    onHvcBalanceChanged = { _, _ -> },
                    hvcCapabilitySupportsHardwareBalance = false,
                    hereticalRouteSelectionFlow = hereticalRouteSelectionFlow,
                    scrobblingState = scrobblingState,
                    lastFmError = null,
                    listenBrainzError = null,
                )
            }
        }
    }
}

// ── Cold-start default — LEFT pane top = PLAYBACK, RIGHT pane top = LIBRARY ──

@PreviewTest
@Preview(
    name = "Settings Gate6 — Landscape two-pane, cold-start default (1280×800)",
    widthDp = TAB_L_W,
    heightDp = TAB_L_H,
)
@Composable
private fun SettingsGate6LandscapeDefault() {
    SettingsGate6LandscapePreviewHost()
}

// ── Active state — HVC/RG/Heretical route on LEFT, Scrobbling connected on RIGHT ──

@PreviewTest
@Preview(
    name = "Settings Gate6 — Landscape two-pane, HVC+RG active / LastFm connected (1280×800)",
    widthDp = TAB_L_W,
    heightDp = TAB_L_H,
)
@Composable
private fun SettingsGate6LandscapeActiveState() {
    SettingsGate6LandscapePreviewHost(
        currentPolicy = FidelityPolicy.HERETICAL,
        hvcPresent = true,
        digitalVolumeEnabled = true,
        replayGainEnabled = true,
        scrobblingState = ScrobblingSettingsState(
            lastFm = ServiceAuthState(enabled = true, authenticated = true, username = "archmagos"),
            listenBrainz = ServiceAuthState(enabled = true, authenticated = false),
        ),
    )
}

// ── Battery banner visible — Geometricus P2-1 full-width-banner judgment call ──

@PreviewTest
@Preview(
    name = "Settings Gate6 — Landscape two-pane, battery banner visible (1280×800)",
    widthDp = TAB_L_W,
    heightDp = TAB_L_H,
)
@Composable
private fun SettingsGate6LandscapeBatteryBanner() {
    SettingsGate6LandscapePreviewHost(
        isBatteryOptimized = true,
    )
}
