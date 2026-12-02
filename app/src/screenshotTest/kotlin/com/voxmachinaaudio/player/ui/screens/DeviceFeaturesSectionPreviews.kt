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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.hvc.ChannelControls
import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitControl
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [DeviceFeaturesSectionContent] — the DEVICE FEATURES
 * `DiagSection` body introduced by the Rite of the Disclosed Faculty (G2).
 *
 * Six fixture scenarios × two width buckets (Regular 360dp / Compact 320dp) = 12 previews.
 *
 * Per the full-roster amendment (Regent ruling 2026-06-14), each FU renders the COMPLETE
 * applicable control roster (UAC2 default = all 15 controls) with unexposed controls
 * shown as "—". The fixture labels below count the controls a fixture EXPOSES; the
 * rendered output is the full roster regardless.
 *
 * **Fixtures:**
 * - (a) HVC present + range — `HVC_CAPABLE_BOTH` with a validated volume range.
 * - (b) HVC present + null range — `HVC_CAPABLE_MASTER`, range null (cache-hit gap → "—").
 *       Exercises I-NO-RANGE-FABRICATION.
 * - (c) HVC absent — `HVC_ABSENT`, no witnesses.
 * - (d) 2 controls exposed — single FU, master-only, Mute + Volume (rest of roster "—").
 * - (e) 7 controls exposed — single FU, master-only (rest "—"). Stress case for the
 *       full 15-row UAC2 roster at one-row-per-control density.
 * - (f) Multi-FU — 2 FUs, 3+ controls exposed each, at Compact width. Validates the
 *       per-FU sub-label register against the DiagSection title at the stress width.
 *
 * Run: `./gradlew :app:validateScreenshotTestDebug`
 * Update references: `./gradlew :app:updateDebugScreenshotTest`
 *
 * Rite of the Disclosed Faculty — G2.
 */

// ── Shared wrapper ────────────────────────────────────────────────────────────

@Composable
private fun DeviceFeaturesPreviewWrapper(
    widthDp: Int,
    content: @Composable () -> Unit,
) {
    val dims = VoxDimensions.from(widthDp, 800)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MatteBlack)
                    .padding(12.dp),
            ) {
                content()
            }
        }
    }
}

// ── Shared fixture data ───────────────────────────────────────────────────────

/** A validated HVC volume range: -50.0…0.0 dB, step 0.00390625 dB (1/256). */
private val sampleRange = HvcVolumeRange(
    usableMinDb = -50.0f,
    maxDb = 0.0f,
    resDb = 0.00390625f, // 1/256 dB — 1 Q7.8 unit
)

/** FU 5: master-only, 2 controls exposed (Mute + Volume, both programmable); rest of roster renders "—". */
private val fu2Control = FeatureUnitWitness(
    unitId = 5,
    sourceId = 4,
    channels = listOf(
        ChannelControls(
            channelIndex = 0,
            controls = mapOf(
                FeatureUnitControl.MUTE to ControlPresence.HOST_PROGRAMMABLE,
                FeatureUnitControl.VOLUME to ControlPresence.HOST_PROGRAMMABLE,
            ),
        ),
    ),
)

/**
 * FU 6: master-only, 7 controls exposed (full-house stress case); the remaining roster
 * renders "—". Stress case for the full 15-row UAC2 roster density.
 */
private val fu7Control = FeatureUnitWitness(
    unitId = 6,
    sourceId = 5,
    channels = listOf(
        ChannelControls(
            channelIndex = 0,
            controls = mapOf(
                FeatureUnitControl.MUTE to ControlPresence.HOST_PROGRAMMABLE,
                FeatureUnitControl.VOLUME to ControlPresence.HOST_PROGRAMMABLE,
                FeatureUnitControl.BASS to ControlPresence.HOST_PROGRAMMABLE,
                FeatureUnitControl.MID to ControlPresence.READ_ONLY,
                FeatureUnitControl.TREBLE to ControlPresence.HOST_PROGRAMMABLE,
                FeatureUnitControl.GRAPHIC_EQUALIZER to ControlPresence.READ_ONLY,
                FeatureUnitControl.LOUDNESS to ControlPresence.PRESENT,
            ),
        ),
    ),
)

/**
 * Multi-FU fixture: two FUs, 3+ controls exposed each (rest of each roster "—").
 * FU 2 is the playback path FU (master + per-channel); FU 7 is a chained tone FU
 * (master-only).
 */
private val fuMulti = listOf(
    FeatureUnitWitness(
        unitId = 2,
        sourceId = 1,
        channels = listOf(
            ChannelControls(
                channelIndex = 0,
                controls = mapOf(
                    FeatureUnitControl.MUTE to ControlPresence.HOST_PROGRAMMABLE,
                    FeatureUnitControl.VOLUME to ControlPresence.HOST_PROGRAMMABLE,
                ),
            ),
            ChannelControls(
                channelIndex = 1,
                controls = mapOf(
                    FeatureUnitControl.VOLUME to ControlPresence.HOST_PROGRAMMABLE,
                ),
            ),
            ChannelControls(
                channelIndex = 2,
                controls = mapOf(
                    FeatureUnitControl.VOLUME to ControlPresence.HOST_PROGRAMMABLE,
                ),
            ),
        ),
    ),
    FeatureUnitWitness(
        unitId = 7,
        sourceId = 2,
        channels = listOf(
            ChannelControls(
                channelIndex = 0,
                controls = mapOf(
                    FeatureUnitControl.BASS to ControlPresence.HOST_PROGRAMMABLE,
                    FeatureUnitControl.MID to ControlPresence.HOST_PROGRAMMABLE,
                    FeatureUnitControl.TREBLE to ControlPresence.HOST_PROGRAMMABLE,
                    FeatureUnitControl.GRAPHIC_EQUALIZER to ControlPresence.READ_ONLY,
                ),
            ),
        ),
    ),
)

// ── Fixture (a): HVC present + range — Regular 360dp ─────────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (a) HVC present + range — Regular 360dp", widthDp = 360, heightDp = 400)
@Composable
private fun DeviceFeaturesA_HvcRange_Regular() {
    DeviceFeaturesPreviewWrapper(widthDp = 360) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_BOTH",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = emptyList(),
            voxDims = VoxDimensions.from(360, 400),
        )
    }
}

// ── Fixture (a): HVC present + range — Compact 320dp ─────────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (a) HVC present + range — Compact 320dp", widthDp = 320, heightDp = 400)
@Composable
private fun DeviceFeaturesA_HvcRange_Compact() {
    DeviceFeaturesPreviewWrapper(widthDp = 320) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_BOTH",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = emptyList(),
            voxDims = VoxDimensions.from(320, 400),
        )
    }
}

// ── Fixture (b): HVC present + null range (cache-hit gap → "—") — Regular ────

@PreviewTest
@Preview(name = "DeviceFeatures — (b) HVC present null range — Regular 360dp", widthDp = 360, heightDp = 300)
@Composable
private fun DeviceFeaturesB_HvcNullRange_Regular() {
    DeviceFeaturesPreviewWrapper(widthDp = 360) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_MASTER",
            hvcVolumeRange = null, // cache-hit gap; I-NO-RANGE-FABRICATION: renders "—"
            featureUnitWitnesses = emptyList(),
            voxDims = VoxDimensions.from(360, 300),
        )
    }
}

// ── Fixture (b): HVC present + null range — Compact 320dp ────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (b) HVC present null range — Compact 320dp", widthDp = 320, heightDp = 300)
@Composable
private fun DeviceFeaturesB_HvcNullRange_Compact() {
    DeviceFeaturesPreviewWrapper(widthDp = 320) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_MASTER",
            hvcVolumeRange = null, // cache-hit gap; I-NO-RANGE-FABRICATION: renders "—"
            featureUnitWitnesses = emptyList(),
            voxDims = VoxDimensions.from(320, 300),
        )
    }
}

// ── Fixture (c): HVC absent — Regular 360dp ───────────────────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (c) HVC absent — Regular 360dp", widthDp = 360, heightDp = 280)
@Composable
private fun DeviceFeaturesC_HvcAbsent_Regular() {
    DeviceFeaturesPreviewWrapper(widthDp = 360) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_ABSENT",
            hvcVolumeRange = null,
            featureUnitWitnesses = emptyList(),
            voxDims = VoxDimensions.from(360, 280),
        )
    }
}

// ── Fixture (c): HVC absent — Compact 320dp ───────────────────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (c) HVC absent — Compact 320dp", widthDp = 320, heightDp = 280)
@Composable
private fun DeviceFeaturesC_HvcAbsent_Compact() {
    DeviceFeaturesPreviewWrapper(widthDp = 320) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_ABSENT",
            hvcVolumeRange = null,
            featureUnitWitnesses = emptyList(),
            voxDims = VoxDimensions.from(320, 280),
        )
    }
}

// ── Fixture (d): 2-control faculty — Regular 360dp ───────────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (d) 2-control faculty — Regular 360dp", widthDp = 360, heightDp = 360)
@Composable
private fun DeviceFeaturesD_TwoControl_Regular() {
    DeviceFeaturesPreviewWrapper(widthDp = 360) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_MASTER",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = listOf(fu2Control),
            voxDims = VoxDimensions.from(360, 360),
        )
    }
}

// ── Fixture (d): 2-control faculty — Compact 320dp ───────────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (d) 2-control faculty — Compact 320dp", widthDp = 320, heightDp = 360)
@Composable
private fun DeviceFeaturesD_TwoControl_Compact() {
    DeviceFeaturesPreviewWrapper(widthDp = 320) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_MASTER",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = listOf(fu2Control),
            voxDims = VoxDimensions.from(320, 360),
        )
    }
}

// ── Fixture (e): 6+-control full-house — Regular 360dp ───────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (e) 7-control full-house — Regular 360dp", widthDp = 360, heightDp = 500)
@Composable
private fun DeviceFeaturesE_FullHouse_Regular() {
    DeviceFeaturesPreviewWrapper(widthDp = 360) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_BOTH",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = listOf(fu7Control),
            voxDims = VoxDimensions.from(360, 500),
        )
    }
}

// ── Fixture (e): 6+-control full-house — Compact 320dp ───────────────────────

@PreviewTest
@Preview(name = "DeviceFeatures — (e) 7-control full-house — Compact 320dp", widthDp = 320, heightDp = 500)
@Composable
private fun DeviceFeaturesE_FullHouse_Compact() {
    DeviceFeaturesPreviewWrapper(widthDp = 320) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_BOTH",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = listOf(fu7Control),
            voxDims = VoxDimensions.from(320, 500),
        )
    }
}

// ── Fixture (f): multi-FU (2 FUs, 3+ controls each) — Regular 360dp ──────────

@PreviewTest
@Preview(name = "DeviceFeatures — (f) multi-FU 2x FUs — Regular 360dp", widthDp = 360, heightDp = 600)
@Composable
private fun DeviceFeaturesF_MultiFu_Regular() {
    DeviceFeaturesPreviewWrapper(widthDp = 360) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_PER_CHANNEL",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = fuMulti,
            voxDims = VoxDimensions.from(360, 600),
        )
    }
}

// ── Fixture (f): multi-FU (2 FUs, 3+ controls each) — Compact 320dp ──────────

@PreviewTest
@Preview(name = "DeviceFeatures — (f) multi-FU 2x FUs — Compact 320dp", widthDp = 320, heightDp = 600)
@Composable
private fun DeviceFeaturesF_MultiFu_Compact() {
    DeviceFeaturesPreviewWrapper(widthDp = 320) {
        DeviceFeaturesSectionContent(
            hvcCapabilityName = "HVC_CAPABLE_PER_CHANNEL",
            hvcVolumeRange = sampleRange,
            featureUnitWitnesses = fuMulti,
            voxDims = VoxDimensions.from(320, 600),
        )
    }
}
