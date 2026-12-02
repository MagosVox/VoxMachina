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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Rite of the Shaped Bit, Gate 3 (ITEM 10) - the MODULATED_DSD creed's picker, state by state, in the
 * REAL Sacred Paths list ([SettingsPlaybackSection]): the three sacred policies, the `registry.M1.1`
 * body divider, the creed's row (greyed with its plain reason, enabled-unselected, or selected with its
 * rate sub-block and one of the four confession lines), the next-track caption BELOW the creed block and the
 * `registry.M1.2` heresy-threshold rule above Heretical. The viewport is cropped to the Fidelity Paths
 * list (390 x 1400 dp - tall enough that the whole FIDELITY PATHS section, the Transition Policy block and its
 * closing rule included, ends inside the frame in every state (the two crossfade sliders with their descriptions, the greyed rows' extra reason line and the
 * confession lines move it), so no golden crops mid-line - and one 320 x 1560 dp preview of the narrowest
 * class, whose wraps run longer),
 * where the full-page `SettingsPreGate6Previews` lock the whole column. Font scale is
 * pinned at 1.0 (no OS accessibility lever); the dropdown MENU is a popup and is exercised by the
 * instrumented `DsdRateDropdownTest`, not drawn here.
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest` / `:app:validateDebugScreenshotTest`.
 */
private const val PICKER_HEIGHT_DP = 1400
private const val PICKER_NARROW_HEIGHT_DP = 1560

private fun nativeProfile(rate: DsdRate) = DescriptorProfile(
    interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
    feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
    channelCount = 2, subslotSize = 4, bitResolution = 32,
    maxPacketSize = 1024, sampleRates = setOf((rate.bitRateHz / 32L).toInt()),
    formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
)

/** A DAC witnessed to carry native DSD128 and DSD256 only (DSD64 and DSD512 are hidden from the dropdown). */
private fun midDac() = DsdCapabilityScanner.DacDsdProfile(
    nativeDsdRates = setOf(DsdRate.DSD128, DsdRate.DSD256),
    nativeProfiles = mapOf(DsdRate.DSD128 to nativeProfile(DsdRate.DSD128), DsdRate.DSD256 to nativeProfile(DsdRate.DSD256)),
)

@Composable
private fun CreedPickerHost(
    currentPolicy: FidelityPolicy,
    inputs: ModulatedRateInputs,
    widthDp: Int = 390,
    heightDp: Int = PICKER_HEIGHT_DP,
) {
    val voxDims = VoxDimensions.from(widthDp, heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides voxDims,
            LocalDensity provides LocalDensity.current,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
            ) {
                SettingsPlaybackSection(
                    currentPolicy = currentPolicy,
                    onPolicyChanged = {},
                    policyChangeEnabled = true,
                    hereticalRoutes = null,
                    hereticalUsbRoutes = null,
                    hereticalRouteSelectionFlow = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
                    onHereticalRouteSelected = null,
                    onHereticalSpeakerSelected = null,
                    onHereticalUsbSelected = null,
                    wiredConnected = null,
                    onHereticalWiredSelected = null,
                    hereticalRouteSettledFlow = MutableStateFlow(true),
                    replayGainEnabled = false,
                    onReplayGainEnabledChanged = null,
                    replayGainMode = ReplayGainMode.TRACK,
                    onReplayGainModeChanged = null,
                    normalizationSource = NormalizationSource.REPLAYGAIN,
                    onLoudnessNormalizationHereticalToggle = null,
                    lnConsentAcknowledged = false,
                    onLnConsentAccept = null,
                    lnAcquisitionEnabled = false,
                    lnMeasuredCoveragePercent = null,
                    onLnInviteFullSpeedScan = null,
                    modulatedInputs = MutableStateFlow(inputs),
                    onModulatedRateSelected = {},
                )
            }
        }
    }
}

@PreviewTest
@Preview(name = "Creed picker - enabled, unselected (DAC with native DSD128/256)", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedEnabledUnselected() {
    CreedPickerHost(FidelityPolicy.BIT_PERFECT, ModulatedRateInputs(dsdProfile = midDac()))
}

@PreviewTest
@Preview(name = "Creed picker - selected, stored rate in force (no confession)", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedSelectedExact() {
    CreedPickerHost(FidelityPolicy.MODULATED_DSD, ModulatedRateInputs(stored = DsdRate.DSD256, dsdProfile = midDac()))
}

@PreviewTest
@Preview(name = "Creed picker - selected, unset (the DAC's lowest)", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedSelectedUnset() {
    CreedPickerHost(FidelityPolicy.MODULATED_DSD, ModulatedRateInputs(stored = null, dsdProfile = midDac()))
}

@PreviewTest
@Preview(name = "Creed picker - selected, stored DSD512 clamped to DSD256", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedSelectedClamped() {
    CreedPickerHost(FidelityPolicy.MODULATED_DSD, ModulatedRateInputs(stored = DsdRate.DSD512, dsdProfile = midDac()))
}

@PreviewTest
@Preview(name = "Creed picker - selected, stored DSD64 below the DAC's lowest", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedSelectedBelowFloor() {
    CreedPickerHost(FidelityPolicy.MODULATED_DSD, ModulatedRateInputs(stored = DsdRate.DSD64, dsdProfile = midDac()))
}

@PreviewTest
@Preview(name = "Creed picker - selected, held to DSD128 by the Engine", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedSelectedHeld() {
    CreedPickerHost(
        FidelityPolicy.MODULATED_DSD,
        ModulatedRateInputs(stored = DsdRate.DSD256, cap = DsdRate.DSD128, dsdProfile = midDac()),
    )
}

@PreviewTest
@Preview(name = "Creed picker - greyed, no DAC witnessed", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedGreyedNoDac() {
    CreedPickerHost(FidelityPolicy.BIT_PERFECT, ModulatedRateInputs.Absent)
}

@PreviewTest
@Preview(name = "Creed picker - greyed, DAC without native DSD", widthDp = 390, heightDp = PICKER_HEIGHT_DP)
@Composable
private fun CreedGreyedNoNative() {
    CreedPickerHost(
        FidelityPolicy.BIT_PERFECT,
        ModulatedRateInputs(dsdProfile = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet(), nativeProfiles = emptyMap())),
    )
}

/**
 * The narrowest class (320 dp): the rate label wraps rather than pushing the dropdown out of the pane, the
 * sub-block aligns to the policy text, and the longest confession line (the below-floor one) wraps inside the
 * pane (Geometricus P2-4).
 */
@PreviewTest
@Preview(name = "Creed picker - selected, below the DAC's lowest, 320 dp", widthDp = 320, heightDp = PICKER_NARROW_HEIGHT_DP)
@Composable
private fun CreedSelectedBelowFloorNarrow() {
    CreedPickerHost(
        FidelityPolicy.MODULATED_DSD,
        ModulatedRateInputs(stored = DsdRate.DSD64, dsdProfile = midDac()),
        widthDp = 320,
        heightDp = PICKER_NARROW_HEIGHT_DP,
    )
}

/**
 * Rite of the Woven Passage, G3 fold (Geometricus P1): the Wide sub-block was drawn by no golden. Wide selected, a
 * ready DAC advertising PCM up to 352.8 kHz and 32-bit, the two crossfade sliders at L = 6 s and S = 2 s, and the
 * Transition Policy block reading Crossfade. Tall enough that the FIDELITY PATHS section's closing rule ends inside the frame.
 */
private const val WIDE_HEIGHT_DP = 1900

private fun wideDac() = listOf(
    DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 1024,
        sampleRates = setOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800),
    ),
)

@Composable
private fun WidePickerHost(widthDp: Int, heightDp: Int) {
    val voxDims = VoxDimensions.from(widthDp, heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides voxDims,
            LocalDensity provides LocalDensity.current,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
            ) {
                SettingsPlaybackSection(
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    policyChangeEnabled = true,
                    hereticalRoutes = null,
                    hereticalUsbRoutes = null,
                    hereticalRouteSelectionFlow = MutableStateFlow(HereticalRouteSelection.BuiltInSpeaker),
                    onHereticalRouteSelected = null,
                    onHereticalSpeakerSelected = null,
                    onHereticalUsbSelected = null,
                    wiredConnected = null,
                    onHereticalWiredSelected = null,
                    hereticalRouteSettledFlow = MutableStateFlow(true),
                    replayGainEnabled = false,
                    onReplayGainEnabledChanged = null,
                    replayGainMode = ReplayGainMode.TRACK,
                    onReplayGainModeChanged = null,
                    normalizationSource = NormalizationSource.REPLAYGAIN,
                    onLoudnessNormalizationHereticalToggle = null,
                    lnConsentAcknowledged = false,
                    onLnConsentAccept = null,
                    lnAcquisitionEnabled = false,
                    lnMeasuredCoveragePercent = null,
                    onLnInviteFullSpeedScan = null,
                    wideTargetInputs = MutableStateFlow(
                        WideTargetInputs(
                            WideOutputTargetState(10, 20, WideOutputTarget.AUTO),
                            vendorId = 10, productId = 20, profiles = wideDac(),
                        ),
                    ),
                    onWideTargetSelected = {},
                    transitionSeconds = 6,
                    skipSeconds = 2,
                )
            }
        }
    }
}

@PreviewTest
@Preview(name = "Wide - sub-block, sliders L=6 S=2, Crossfade heading, Regular 390", widthDp = 390, heightDp = WIDE_HEIGHT_DP)
@Composable
private fun WideSlidersRegular() {
    WidePickerHost(widthDp = 390, heightDp = WIDE_HEIGHT_DP)
}

@PreviewTest
@Preview(name = "Wide - sub-block, sliders L=6 S=2, Crossfade heading, Compact 320", widthDp = 320, heightDp = WIDE_HEIGHT_DP)
@Composable
private fun WideSlidersCompact() {
    WidePickerHost(widthDp = 320, heightDp = WIDE_HEIGHT_DP)
}
