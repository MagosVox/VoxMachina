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
import com.voxmachinaaudio.player.ui.screens.SettingsScreen
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Twin Naves Gate 6, Phase 1 — pre-extraction golden lock.
 *
 * `SettingsScreen.kt` (3,403 ln, pre-extraction) is a single scrolling `Column` —
 * there is no section-scoped composable to preview in isolation before the F6
 * decomposition lands. Per the §15b golden-drift protocol, these previews render
 * the FULL [SettingsScreen] at a generous `heightDp` (well beyond the Regular
 * 390×844 device viewport) so the entire scrollable content — PLAYBACK through
 * ABOUT — composes and paints in one screenshot with no clipped/unscrolled tail.
 * Precedent for oversized `heightDp` full-content regression locks:
 * `AssayRevealPreviews.kt` (390×1100 "regression lock"),
 * `AuguryCardPreviews.kt` (390×1400).
 *
 * Each preview below varies fixture state to spotlight one named section
 * (PLAYBACK / OUTPUT / LIBRARY / DISPLAY / SCROBBLING / ABOUT), but because the
 * render is full-page, EVERY preview attests EVERY section at that fixture
 * state — this is deliberately redundant coverage, not a gap: INV-6a (portrait
 * byte-identical after extraction) is a whole-column invariant, and six
 * independent full-page baselines under six different fixture states gives six
 * independent chances to catch a stray extraction diff anywhere in the column.
 *
 * The Advanced Diagnostics / Artificer's Annex rows are NOT visually distinct
 * from the rest of OUTPUT (same row shape as Refresh Library etc.) — they are
 * captured as part of the OUTPUT-spotlight preview's full-page render, per the
 * §15b instruction to fold non-distinct regions into their host section.
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest` / `:app:validateDebugScreenshotTest`.
 */
private const val FULL_SCROLL_HEIGHT_DP = 2500

@Composable
private fun SettingsPreGate6PreviewHost(
    currentPolicy: FidelityPolicy = FidelityPolicy.BIT_PERFECT,
    hvcPresent: Boolean = false,
    digitalVolumeEnabled: Boolean = false,
    replayGainEnabled: Boolean = false,
    keepScreenOn: Boolean = false,
    onRefreshLibrary: (() -> Unit)? = { },
    onRescanLibrary: (() -> Unit)? = { },
    isRefreshEnabled: Boolean = true,
    isRescanEnabled: Boolean = true,
    scrobblingState: ScrobblingSettingsState = ScrobblingSettingsState(),
    lastFmError: String? = null,
    listenBrainzError: String? = null,
) {
    val voxDims = VoxDimensions.from(390, FULL_SCROLL_HEIGHT_DP)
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
                    isBatteryOptimized = false,
                    onRequestBatteryExemption = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onCodexTap = {},
                    onHeretikaTap = {},
                    onLegalTap = {},
                    onLibraryManagementTap = {},
                    onForgeConnectTap = {},
                    onRescanLibrary = onRescanLibrary,
                    onRefreshLibrary = onRefreshLibrary,
                    isRefreshEnabled = isRefreshEnabled,
                    isRescanEnabled = isRescanEnabled,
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
                    scrobblingState = scrobblingState,
                    lastFmError = lastFmError,
                    listenBrainzError = listenBrainzError,
                )
            }
        }
    }
}

// ── PLAYBACK spotlight — HERETICAL selected, route picker + heretical RG/LN visible ──

@PreviewTest
@Preview(
    name = "Pre-Gate6 PLAYBACK spotlight — Heretical route picker (Regular 390×full-scroll)",
    widthDp = 390,
    heightDp = FULL_SCROLL_HEIGHT_DP,
)
@Composable
private fun PreGate6PlaybackSpotlight() {
    SettingsPreGate6PreviewHost(currentPolicy = FidelityPolicy.HERETICAL, replayGainEnabled = true)
}

// ── OUTPUT spotlight — HVC present + DVC/RG expanded (also covers AdvDiag/Annex rows) ──

@PreviewTest
@Preview(
    name = "Pre-Gate6 OUTPUT spotlight — HVC present, DVC expanded (Regular 390×full-scroll)",
    widthDp = 390,
    heightDp = FULL_SCROLL_HEIGHT_DP,
)
@Composable
private fun PreGate6OutputSpotlight() {
    SettingsPreGate6PreviewHost(
        currentPolicy = FidelityPolicy.BIT_PERFECT,
        hvcPresent = true,
        digitalVolumeEnabled = true,
        replayGainEnabled = true,
    )
}

// ── LIBRARY spotlight — Refresh + Rescan rows both enabled ──

@PreviewTest
@Preview(
    name = "Pre-Gate6 LIBRARY spotlight — Refresh + Rescan enabled (Regular 390×full-scroll)",
    widthDp = 390,
    heightDp = FULL_SCROLL_HEIGHT_DP,
)
@Composable
private fun PreGate6LibrarySpotlight() {
    SettingsPreGate6PreviewHost(isRefreshEnabled = true, isRescanEnabled = true)
}

// ── DISPLAY spotlight — Keep screen on toggled true ──

@PreviewTest
@Preview(
    name = "Pre-Gate6 DISPLAY spotlight — Keep screen on TRUE (Regular 390×full-scroll)",
    widthDp = 390,
    heightDp = FULL_SCROLL_HEIGHT_DP,
)
@Composable
private fun PreGate6DisplaySpotlight() {
    SettingsPreGate6PreviewHost(keepScreenOn = true)
}

// ── SCROBBLING spotlight — Last.fm authenticated, ListenBrainz error surfaced ──

@PreviewTest
@Preview(
    name = "Pre-Gate6 SCROBBLING spotlight — LastFm connected, LB error (Regular 390×full-scroll)",
    widthDp = 390,
    heightDp = FULL_SCROLL_HEIGHT_DP,
)
@Composable
private fun PreGate6ScrobblingSpotlight() {
    SettingsPreGate6PreviewHost(
        scrobblingState = ScrobblingSettingsState(
            lastFm = ServiceAuthState(enabled = true, authenticated = true, username = "archmagos"),
            listenBrainz = ServiceAuthState(enabled = true, authenticated = false),
        ),
        listenBrainzError = "Token validation failed.",
    )
}

// ── ABOUT spotlight — default cold-start state (Codex / Legal / Connect / logo / version) ──

@PreviewTest
@Preview(
    name = "Pre-Gate6 ABOUT spotlight — cold-start default (Regular 390×full-scroll)",
    widthDp = 390,
    heightDp = FULL_SCROLL_HEIGHT_DP,
)
@Composable
private fun PreGate6AboutSpotlight() {
    SettingsPreGate6PreviewHost()
}
