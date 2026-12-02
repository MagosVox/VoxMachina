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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.bt.BtRoute
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.ui.components.HereticalPipelineCard
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow

// ─────────────────────────────────────────────────────────────────────────────
// Wayward Rite §V.3 — Heretical surface screenshot previews
//
// Covers:
//   1. HereticalPipelineCard — AudioTrack/speaker variant
//   2. HereticalPipelineCard — Bluetooth/LDAC variant
//   3. Opacity disclosure dialog — AudioTrack variant (inline)
//   4. Opacity disclosure dialog — BT variant (inline)
//   5. Heretical fidelity badge — four route labels
//   6. Settings HERETICAL route picker — expanded dropdown
//   7. Advanced Diagnostics heretical sections ([HERETICAL OUTPUT] + [BT LINK])
//
// Run: ./gradlew :app:updateDebugScreenshotTest
// ─────────────────────────────────────────────────────────────────────────────

// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported below), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move.
private const val PREVIEW_WIDTH_DP = 390
private const val PREVIEW_HEIGHT_DP = 844

// ── Sample data ───────────────────────────────────────────────────────────────

// V.3b: SAMPLE_SPEAKER_DIAG — the most common heretical route: built-in speaker.
// outputRoute = HereticalRoute.Speaker (the §III.J floor). This variant was previously
// unreachable because HereticalDiagnosticsSnapshot.profile was always a BtProfile value,
// making isBt always true. The V.3b data-layer fix adds outputRoute to the snapshot.
private val SAMPLE_SPEAKER_DIAG = HereticalDiagnostics(
    snapshot = HereticalDiagnosticsSnapshot(
        codec = null,
        sampleRateHz = 44_100,
        bitsPerSample = 16,
        isCodecWitnessed = false,
        deviceProductName = "Built-in Speaker",
        profile = null,
        outputRoute = HereticalRoute.Speaker,
        dspConstructionWarnings = emptyList(),
        codecShiftHistory = emptyList(),
    ),
)

// AudioTrack/A2DP unwitnessed-codec variant — represents the BT route where codec
// detection failed (codec=null, isCodecWitnessed=false).
// V.3b: outputRoute = HereticalRoute.Bluetooth with null codec (detection failed).
private val SAMPLE_AUDIOTRACK_DIAG = HereticalDiagnostics(
    snapshot = HereticalDiagnosticsSnapshot(
        codec = null,
        sampleRateHz = 44_100,
        bitsPerSample = 16,
        isCodecWitnessed = false,
        deviceProductName = "A2DP device (codec unknown)",
        profile = BtProfile.A2DP,
        outputRoute = HereticalRoute.Bluetooth(codec = null, profile = BtProfile.A2DP),
        dspConstructionWarnings = emptyList(),
        codecShiftHistory = emptyList(),
    ),
)

private val SAMPLE_BT_DIAG = HereticalDiagnostics(
    snapshot = HereticalDiagnosticsSnapshot(
        codec = BtCodec.LDAC,
        sampleRateHz = 96_000,
        bitsPerSample = 24,
        isCodecWitnessed = true,
        deviceProductName = "WH-1000XM5",
        profile = BtProfile.A2DP,
        outputRoute = HereticalRoute.Bluetooth(codec = "LDAC", profile = BtProfile.A2DP),
        dspConstructionWarnings = emptyList(),
        codecShiftHistory = emptyList(),
    ),
)

// ─────────────────────────────────────────────────────────────────────────────
// 1 + 2: HereticalPipelineCard
// ─────────────────────────────────────────────────────────────────────────────

// V.3b: Speaker variant — the most common heretical route, previously a dead code path.
// This preview exercises the HereticalRoute.Speaker branch in HereticalPipelineCard
// and verifies that badge + card show "SPEAKER" (not "USB (SHARED)").
@PreviewTest
@Preview(
    name = "Heretical Pipeline Card — Speaker (V.3b)",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun HereticalPipelineCardSpeaker() {
    HereticalCardPreview(diag = SAMPLE_SPEAKER_DIAG)
}

@PreviewTest
@Preview(
    name = "Heretical Pipeline Card — A2DP unwitnessed codec",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun HereticalPipelineCardAudioTrack() {
    HereticalCardPreview(diag = SAMPLE_AUDIOTRACK_DIAG)
}

@PreviewTest
@Preview(
    name = "Heretical Pipeline Card — BT LDAC",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun HereticalPipelineCardBt() {
    HereticalCardPreview(diag = SAMPLE_BT_DIAG)
}

@Composable
private fun HereticalCardPreview(diag: HereticalDiagnostics) {
    val voxDims = VoxDimensions.from(PREVIEW_WIDTH_DP, PREVIEW_HEIGHT_DP)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides voxDims,
            LocalDensity provides LocalDensity.current,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(16.dp),
            ) {
                HereticalPipelineCard(diag = diag)
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 3 + 4: Opacity disclosure dialog
// The dialog is local state inside HereticalPipelineCard, so these previews
// render the AlertDialog composable inline — identical content, honest shape.
// ─────────────────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Opacity Dialog — AudioTrack mixer variant",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun OpacityDialogAudioTrack() {
    OpacityDialogPreview(isBt = false)
}

@PreviewTest
@Preview(
    name = "Opacity Dialog — BT variant",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun OpacityDialogBt() {
    OpacityDialogPreview(isBt = true)
}

@Composable
private fun OpacityDialogPreview(isBt: Boolean) {
    val dialogBody = if (isBt) {
        "The Engine built this session to the AudioTrack boundary and handed the stream to Android. " +
        "Beyond that point, the Android mixer and the Bluetooth codec re-encode the audio — a lossy " +
        "step the Engine cannot witness or verify. The connection quality and codec overhead vary " +
        "with device, distance, and interference.\n\n" +
        "What the Engine can report — source format, AudioTrack parameters, codec identity — " +
        "is shown above. What happens beyond the codec hand-off is outside the Engine's reach."
    } else {
        "The Engine delivered the stream to the Android AudioTrack. From there, the Android audio " +
        "mixer handles routing to the output device. The Engine cannot witness what transformations, " +
        "if any, occur inside the mixer or the shared USB audio path.\n\n" +
        "This path bypasses the Engine's dedicated ISO transport and DAC witness. " +
        "Source format and AudioTrack parameters are reported as asserted; the output to the device " +
        "is not independently verified."
    }
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MatteBlack),
        ) {
            AlertDialog(
                onDismissRequest = {},
                containerColor = MatteBlack,
                modifier = Modifier.auramiteBorder(),
                title = { VoxDialogTitle("Heretical Path") },
                text = {
                    Text(
                        text = dialogBody,
                        color = DimWhite,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {}) {
                        Text("I understand", color = WarmWhiteAccent)
                    }
                },
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 5: Heretical fidelity badge — four route labels
// The badge is "HERETICAL · <route>" Text rendered in BadgeHeretical color,
// private inside TrackDiagnosticsPanel. Rendered inline here — faithful copy.
// ─────────────────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Heretical Badge — all four route labels",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = 200,
)
@Composable
private fun HereticalBadgeAllRoutes() {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MatteBlack)
                .padding(16.dp),
        ) {
            Column {
                listOf(
                    "HERETICAL · SPEAKER",
                    "HERETICAL · WIRED",
                    "HERETICAL · USB (SHARED)",
                    "HERETICAL · LDAC",
                ).forEach { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = com.voxmachinaaudio.player.ui.theme.BadgeHeretical,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 6: Settings HERETICAL route picker — expanded with two BT routes
// ─────────────────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Settings — HERETICAL route picker expanded",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun SettingsHereticalRoutePicker() {
    val voxDims = VoxDimensions.from(PREVIEW_WIDTH_DP, PREVIEW_HEIGHT_DP)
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
                    replayGainEnabled = false,
                    onReplayGainEnabledChanged = {},
                    rgSink = RgSink.DISABLED,
                    onRgSinkChanged = {},
                    hvcPresent = false,
                    hvcVolumeDb = -20f,
                    onHvcVolumeDbChanged = {},
                    hvcBalanceLeftDb = 0f,
                    hvcBalanceRightDb = 0f,
                    onHvcBalanceChanged = { _, _ -> },
                    hvcCapabilitySupportsHardwareBalance = false,
                    hereticalRoutes = MutableStateFlow(listOf(
                        BtRoute(
                            deviceId = 1,
                            productName = "WH-1000XM5",
                            profile = BtProfile.A2DP,
                            codec = BtCodec.LDAC,
                            sampleRateHz = 96_000,
                            bitsPerSample = 24,
                        ),
                        BtRoute(
                            deviceId = 2,
                            productName = "Galaxy Buds Pro",
                            profile = BtProfile.A2DP,
                            codec = BtCodec.AAC,
                            sampleRateHz = 44_100,
                            bitsPerSample = 16,
                        ),
                    )),
                    hereticalRouteSelectionFlow = MutableStateFlow(com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection.Bt("WH-1000XM5", BtProfile.A2DP)),
                    onHereticalRouteSelected = { _, _ -> },
                    hereticalRouteSettledFlow = MutableStateFlow(true), // FIX C: renamed from miniFlipInProgress; true = picker enabled
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 7: Advanced Diagnostics — heretical sections
// ─────────────────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Adv Diagnostics — Heretical AudioTrack sections",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun AdvDiagHereticalAudioTrack() {
    AdvDiagHereticalPreview(diag = SAMPLE_AUDIOTRACK_DIAG)
}

@PreviewTest
@Preview(
    name = "Adv Diagnostics — Heretical BT LDAC sections",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP - SYSTEM_INSET_DP_3BUTTON,
)
@Composable
private fun AdvDiagHereticalBt() {
    AdvDiagHereticalPreview(diag = SAMPLE_BT_DIAG)
}

@Composable
private fun AdvDiagHereticalPreview(diag: HereticalDiagnostics) {
    val voxDims = VoxDimensions.from(PREVIEW_WIDTH_DP, PREVIEW_HEIGHT_DP)
    val playbackFlow = MutableStateFlow(PlaybackDiagnostics())
    val pipelineFlow = MutableStateFlow<PipelineDiagnostics>(diag)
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
                AdvancedDiagnosticsScreen(
                    sessionStructural = null,
                    diagnosticsFlow = playbackFlow,
                    onExport = {},
                    onBack = {},
                    pipelineDiagFlow = pipelineFlow,
                )
            }
        }
    }
}
