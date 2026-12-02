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
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.scrobble.ScrobblingSettingsState
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.ui.screens.dsp.ResamplerSubSection
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * Squared Nave evidentiary carnage — Rite of the Squared Nave §0/§6 clamping-band
 * witness, Z Fold 4/5 unfolded portrait-posture canvas (690×829dp), classified
 * Landscape under the proposed aspect predicate (0.832 ratio, admissible band
 * 0.800–0.832 per campaign doc §0).
 *
 * EVIDENTIARY ONLY, NOT FOR COMMIT. Renders the flagship two-pane naves at the
 * width where every named TwoPaneSpec resolves CLAMPED per §6's pane matrix:
 * Library right pane re-buckets to Compact (320dp), the four .50 specs
 * (Playlists/Dsp/Settings) clamp left to 360dp, CodexToc clamps left to 260dp.
 * No production code is touched; `VoxDimensions.from` + `LocalVoxDimensions`
 * are the same seam every shipped landscape golden already drives.
 *
 * Run: `./gradlew :app:validateDebugScreenshotTest --tests "*SquaredNaveEvidentiary*"`
 * (read-only; these previews have no reference images and will report as
 * missing — the RENDERED actuals under
 * `app/build/outputs/screenshotTest-results/preview/debug/rendered/` are the
 * deliverable). Do NOT run `updateDebugScreenshotTest` against this file.
 */
private const val SN_W = 690
private const val SN_H = 829

@Composable
private fun SquaredNaveFrame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = SN_W, heightDp = SN_H, orientation = VoxOrientation.Landscape)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}

// ── Settings two-pane — clamped left to 360dp (fixture per SettingsGate6LandscapePreviews) ──

@PreviewTest
@Preview(name = "Squared Nave — Settings, Landscape two-pane clamped (690×829)", widthDp = SN_W, heightDp = SN_H)
@Composable
private fun SquaredNaveSettingsTwoPane() {
    SquaredNaveFrame {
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
            hereticalRouteSelectionFlow = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
            scrobblingState = ScrobblingSettingsState(),
            lastFmError = null,
            listenBrainzError = null,
        )
    }
}

// ── EQ two-pane, Parametric — clamped left to 360dp (fixture per EqScreenPreGate5Previews) ──

private val squaredNaveParametricBands5: List<BiquadBand> = listOf(
    BiquadBand(frequency = 60f, gainDb = 3.0f, q = 0.71f, type = FilterType.LOW_SHELF),
    BiquadBand(frequency = 250f, gainDb = -2.5f, q = 1.4f, type = FilterType.PEAK),
    BiquadBand(frequency = 1000f, gainDb = 1.5f, q = 1.0f, type = FilterType.PEAK),
    BiquadBand(frequency = 4000f, gainDb = -1.0f, q = 2.0f, type = FilterType.PEAK),
    BiquadBand(frequency = 12000f, gainDb = 2.0f, q = 0.71f, type = FilterType.HIGH_SHELF),
)

@PreviewTest
@Preview(name = "Squared Nave — EQ Parametric, Landscape two-pane clamped (690×829)", widthDp = SN_W, heightDp = SN_H)
@Composable
private fun SquaredNaveEqParametricTwoPane() {
    SquaredNaveFrame {
        EqScreen(
            config = EqConfiguration(mode = EqMode.PARAMETRIC, bands = squaredNaveParametricBands5, enabled = true),
            isBitPerfect = false,
            presets = emptyList(),
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 44_100,
        )
    }
}

// ── Resampler two-pane — clamped left to 360dp (fixture per DspSubTabsPreGate5Previews) ──

// ResamplerImpulseChart requires coefficients.size >= 8192 (taps=8192, phases=64,
// tapsPerPhase=128) to render a non-null stem plot — mirrors the Gate 5 fixture verbatim.
private val squaredNaveResamplerCoefficients: FloatArray = FloatArray(8192) { n ->
    val phase = n % 64
    val tap = n / 64
    (sin(2.0 * PI * tap / 128.0) * exp(-tap / 40.0) * (1.0 - phase / 128.0)).toFloat()
}

private val squaredNaveResamplerFrequencyResponseDb: FloatArray = FloatArray(500) { i ->
    val f = i / 500f
    (-0.5f - 40f * f.let { it * it * it * it * it * it * it * it })
}

@PreviewTest
@Preview(name = "Squared Nave — Resampler, Landscape two-pane clamped (690×829)", widthDp = SN_W, heightDp = SN_H)
@Composable
private fun SquaredNaveResamplerTwoPane() {
    SquaredNaveFrame {
        ResamplerSubSection(
            currentMode = ResamplerFilterMode.MATHEMATICAL,
            isBitPerfect = false,
            onModeSelected = {},
            coefficients = squaredNaveResamplerCoefficients,
            frequencyResponseDb = squaredNaveResamplerFrequencyResponseDb,
            isResampling = true,
            sourceRateHz = 44_100,
            targetRateHz = 48_000,
            displaySampleRateHz = 48_000,
            isSessionActive = true,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
        )
    }
}

// ── Codex TOC|book — clamped left to 260dp everywhere (fixture per CodexScreenGate7Previews) ──

@PreviewTest
@Preview(name = "Squared Nave — Codex, TOC + book two-pane clamped (690×829)", widthDp = SN_W, heightDp = SN_H)
@Composable
private fun SquaredNaveCodexTwoPane() {
    SquaredNaveFrame {
        CodexScreen(onBack = {})
    }
}

// ── Heretika TOC|book (flipFrozen) — cheap add, fixture per HeretikaScreenGate7Previews ──

@PreviewTest
@Preview(name = "Squared Nave — Heretika, TOC + book two-pane clamped (690×829)", widthDp = SN_W, heightDp = SN_H)
@Composable
private fun SquaredNaveHeretikaTwoPane() {
    SquaredNaveFrame {
        HeretikaScreen(
            onBack = {},
            sanctumUnlockedFlow = flowOf(true),
            xxviiReadFlow = flowOf(true),
            hereticalCompletionsFlow = flowOf(0L),
            flipFrozen = true,
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// REV3 §0a boundary cases — SQUARED_NAVE_MIN_WIDTH_DP = 730 second condition
// added atop the 0.82 ratio. Positive: OnePlus Open 756×813 (0.930 ratio,
// 756 ≥ 730 width) → Landscape, UNCLAMPED at .50 (Settings/EQ), TOC clamps to
// 260 BY DESIGN (Codex). Negative: Honor Magic V2 719×781 (0.920 ratio BUT
// 719 < 730 width) → classified PORTRAIT, single column, honest and untouched.
// ═══════════════════════════════════════════════════════════════════════════

private const val SN756_W = 756
private const val SN756_H = 813
private const val SN719_W = 719
private const val SN719_H = 781

@Composable
private fun SquaredNave756Frame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = SN756_W, heightDp = SN756_H, orientation = VoxOrientation.Landscape)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SquaredNave719Frame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = SN719_W, heightDp = SN719_H, orientation = VoxOrientation.Portrait)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}

// ── POSITIVE — OnePlus Open 756×813, Landscape, UNCLAMPED two-pane (~377/377) ──

@PreviewTest
@Preview(name = "Squared Nave — Settings, Landscape two-pane UNCLAMPED (756×813)", widthDp = SN756_W, heightDp = SN756_H)
@Composable
private fun SquaredNave756Settings() {
    SquaredNave756Frame {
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
            hereticalRouteSelectionFlow = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
            scrobblingState = ScrobblingSettingsState(),
            lastFmError = null,
            listenBrainzError = null,
        )
    }
}

@PreviewTest
@Preview(name = "Squared Nave — EQ Parametric, Landscape two-pane UNCLAMPED (756×813)", widthDp = SN756_W, heightDp = SN756_H)
@Composable
private fun SquaredNave756Eq() {
    SquaredNave756Frame {
        EqScreen(
            config = EqConfiguration(mode = EqMode.PARAMETRIC, bands = squaredNaveParametricBands5, enabled = true),
            isBitPerfect = false,
            presets = emptyList(),
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 44_100,
        )
    }
}

@PreviewTest
@Preview(name = "Squared Nave — Codex, TOC + book two-pane (TOC clamps to 260 BY DESIGN) (756×813)", widthDp = SN756_W, heightDp = SN756_H)
@Composable
private fun SquaredNave756Codex() {
    SquaredNave756Frame {
        CodexScreen(onBack = {})
    }
}

// ── NEGATIVE — Honor Magic V2 719×781, rev3-REJECTED (width < 730) → PORTRAIT ──

@PreviewTest
@Preview(name = "Squared Nave — Settings, PORTRAIT single column (719×781, rev3-rejected)", widthDp = SN719_W, heightDp = SN719_H)
@Composable
private fun SquaredNave719SettingsPortrait() {
    SquaredNave719Frame {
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
            hereticalRouteSelectionFlow = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
            scrobblingState = ScrobblingSettingsState(),
            lastFmError = null,
            listenBrainzError = null,
        )
    }
}

@PreviewTest
@Preview(name = "Squared Nave — Codex, PORTRAIT single column TOC dropdown closed (719×781, rev3-rejected)", widthDp = SN719_W, heightDp = SN719_H)
@Composable
private fun SquaredNave719CodexPortrait() {
    SquaredNave719Frame {
        CodexScreen(onBack = {})
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// D3 WITNESS — TRUE SHIPPING LANDSCAPE (post-park). The Squared Nave is
// PARKED; the canvases above never ship. This witness asks whether the
// defects photographed on the dead canvases (EQ Parametric Q-value
// digit-stacking, presets/mode-toggle row overflow) also live in the
// narrowest SHIPPING landscape habitat: a Z Fold 4/5 ROTATED to true OS
// landscape — 829×690dp, Dsp .50 spec → ~414dp panes, the narrowest pane
// width Twin Naves ships (goldens otherwise jump 390 → 640).
// ═══════════════════════════════════════════════════════════════════════════

private const val SHIP_LS_W = 829
private const val SHIP_LS_H = 690

@Composable
private fun ShippingLandscapeFrame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = SHIP_LS_W, heightDp = SHIP_LS_H, orientation = VoxOrientation.Landscape)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}

@PreviewTest
@Preview(name = "D3 witness — EQ Parametric, TRUE landscape, narrowest shipping panes (829×690)", widthDp = SHIP_LS_W, heightDp = SHIP_LS_H)
@Composable
private fun ShippingLandscapeEqParametric() {
    ShippingLandscapeFrame {
        EqScreen(
            config = EqConfiguration(mode = EqMode.PARAMETRIC, bands = squaredNaveParametricBands5, enabled = true),
            isBitPerfect = false,
            presets = emptyList(),
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 44_100,
        )
    }
}
