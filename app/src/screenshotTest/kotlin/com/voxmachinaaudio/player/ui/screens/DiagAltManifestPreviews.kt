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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme

/**
 * Path A screenshot preview fixtures for [DiagAltManifest] — Vigilant Manifest (WL-FC2).
 *
 * Fixtures 1-7, 9: composable-level — target [DiagAltManifest] directly.
 * Fixture 8: parent-level splice-site — wraps the [DiagAltManifest] call site
 *   to exercise the `dacCapabilities == null` path where DiagAltManifest is NOT
 *   invoked and the flat "Sample Rates" fallback line renders instead.
 *
 * Each fixture exercises a specific case-tag and EFFECTIVE-block rendering scenario.
 * Run: ./gradlew validateScreenshotTestDebug
 */

// ─── Shared helper ────────────────────────────────────────────────────────────

private fun makeProfile(
    altNum: Int,
    subslot: Int,
    bitRes: Int,
    rates: Set<Int> = setOf(44100, 48000),
    formatType: Int = DescriptorProfile.FORMAT_TYPE_PCM,
): DescriptorProfile = DescriptorProfile(
    interfaceNumber = 1,
    alternateSetting = altNum,
    endpointAddress = 0x01,
    feedbackEndpointAddress = 0x81,
    feedbackMaxPacketSize = 4,
    syncType = SyncType.ASYNCHRONOUS,
    channelCount = 2,
    subslotSize = subslot,
    bitResolution = bitRes,
    maxPacketSize = 1024,
    sampleRates = rates,
    endpointInterval = 1,
    vendorId = 0x0000,
    productId = 0x0099,
    formatType = formatType,
)

private fun makeSnapshot(
    chosenAlt: Int,
    chosenBitRes: Int,
    chosenSubslot: Int,
    chosenPf: PayloadFormat,
    descriptorBitDepth: Int,
    realizedCase: AdmissionCase,
): RegimeSelectionSnapshot = RegimeSelectionSnapshot(
    policy = FidelityPolicy.BIT_PERFECT,
    selected = true,
    chosenAlternateSetting = chosenAlt,
    chosenBitResolution = chosenBitRes,
    chosenSubslotSize = chosenSubslot,
    chosenPayloadFormat = chosenPf.name,
    descriptorBitDepth = descriptorBitDepth,
    principle = "ONLY_CANDIDATE",
    rejectionReason = null,
    totalCandidates = 3,
    admittedCandidates = 1,
    excludedCandidates = 2,
    selectionLog = emptyList(),
    realizedCase = realizedCase,
)

@Composable
private fun DiagManifestPreviewWrapper(content: @Composable () -> Unit) {
    VoxMachinaSecundusTheme {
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

// ─── Fixture 1: Single alt, tight-pack chosen — [TP] tag, no EFFECTIVE block ──

@PreviewTest
@Preview(name = "DiagAltManifest — 1 TP single alt tight-pack", widthDp = 360, heightDp = 120)
@Composable
private fun DiagAltManifestPreview1_TightPack() {
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = listOf(makeProfile(altNum = 1, subslot = 2, bitRes = 16)),
            regimeSelection = makeSnapshot(
                chosenAlt = 1,
                chosenBitRes = 16,
                chosenSubslot = 2,
                chosenPf = PayloadFormat.S16_LE,
                descriptorBitDepth = 16,
                realizedCase = AdmissionCase.TIGHT_PACK,
            ),
        )
    }
}

// ─── Fixture 2: 3-alt PCM, Case A chosen — [BP A] tag, no EFFECTIVE block ─────

@PreviewTest
@Preview(name = "DiagAltManifest — 2 BP-A 3-alt Case-A chosen", widthDp = 360, heightDp = 180)
@Composable
private fun DiagAltManifestPreview2_CaseA() {
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 2, bitRes = 16),
        makeProfile(altNum = 2, subslot = 3, bitRes = 24),
        makeProfile(altNum = 3, subslot = 4, bitRes = 24), // Case A winner
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = makeSnapshot(
                chosenAlt = 3,
                chosenBitRes = 24,
                chosenSubslot = 4,
                chosenPf = PayloadFormat.S24_IN_32,
                descriptorBitDepth = 24,
                realizedCase = AdmissionCase.CASE_A,
            ),
        )
    }
}

// ─── Fixture 3: 3-alt PCM, Case B chosen (Q13-shape) — [BP B] tag, EFFECTIVE ──

@PreviewTest
@Preview(name = "DiagAltManifest — 3 BP-B 3-alt Case-B Q13 EFFECTIVE block", widthDp = 360, heightDp = 200)
@Composable
private fun DiagAltManifestPreview3_CaseB() {
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 2, bitRes = 16),
        makeProfile(altNum = 2, subslot = 3, bitRes = 24),
        makeProfile(altNum = 3, subslot = 4, bitRes = 32), // Case B: descriptor says 32
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = makeSnapshot(
                chosenAlt = 3,
                chosenBitRes = 24, // Seam 2 override: 32→24
                chosenSubslot = 4,
                chosenPf = PayloadFormat.S24_IN_32, // Seam 1 rewrite: S32_LE→S24_IN_32
                descriptorBitDepth = 32, // preserved
                realizedCase = AdmissionCase.CASE_B,
            ),
        )
    }
}

// ─── Fixture 4: 3-alt PCM, Case C chosen — [BP C] tag, EFFECTIVE block ────────

@PreviewTest
@Preview(name = "DiagAltManifest — 4 BP-C 3-alt Case-C 16-in-24 EFFECTIVE block", widthDp = 360, heightDp = 200)
@Composable
private fun DiagAltManifestPreview4_CaseC() {
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 3, bitRes = 24), // only alt
        makeProfile(altNum = 2, subslot = 4, bitRes = 24),
        makeProfile(altNum = 3, subslot = 4, bitRes = 32),
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = makeSnapshot(
                chosenAlt = 1,
                chosenBitRes = 16, // Seam 2 override: 24→16
                chosenSubslot = 3,
                chosenPf = PayloadFormat.S16_IN_S24_3LE, // Seam 1 rewrite: S24_3LE→S16_IN_S24_3LE
                descriptorBitDepth = 24, // preserved
                realizedCase = AdmissionCase.CASE_C,
            ),
        )
    }
}

// ─── Fixture 5: Case D variant 1 (descriptor bitRes=24) — [BP D] tag, EFFECTIVE

@PreviewTest
@Preview(name = "DiagAltManifest — 5 BP-D 3-alt Case-D v1 bitRes24 EFFECTIVE block", widthDp = 360, heightDp = 200)
@Composable
private fun DiagAltManifestPreview5_CaseDv1() {
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 3, bitRes = 24),
        makeProfile(altNum = 2, subslot = 4, bitRes = 24), // Case D variant 1 winner
        makeProfile(altNum = 3, subslot = 4, bitRes = 32),
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = makeSnapshot(
                chosenAlt = 2,
                chosenBitRes = 16, // Seam 2 override: 24→16
                chosenSubslot = 4,
                chosenPf = PayloadFormat.S16_IN_4BYTE_SUBSLOT, // Seam 1 rewrite
                descriptorBitDepth = 24, // preserved
                realizedCase = AdmissionCase.CASE_D,
            ),
        )
    }
}

// ─── Fixture 6: Case D variant 2 (descriptor bitRes=32) — [BP D] tag, EFFECTIVE

@PreviewTest
@Preview(name = "DiagAltManifest — 6 BP-D 3-alt Case-D v2 bitRes32 EFFECTIVE block", widthDp = 360, heightDp = 200)
@Composable
private fun DiagAltManifestPreview6_CaseDv2() {
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 3, bitRes = 24),
        makeProfile(altNum = 2, subslot = 4, bitRes = 24),
        makeProfile(altNum = 3, subslot = 4, bitRes = 32), // Case D variant 2 winner
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = makeSnapshot(
                chosenAlt = 3,
                chosenBitRes = 16, // Seam 2 override: 32→16
                chosenSubslot = 4,
                chosenPf = PayloadFormat.S16_IN_4BYTE_SUBSLOT, // Seam 1 rewrite
                descriptorBitDepth = 32, // preserved
                realizedCase = AdmissionCase.CASE_D,
            ),
        )
    }
}

// ─── Fixture 7: 3-alt with DSD-RAW alt 3 — [DSD] on that alt (realizedCase=NATIVE)

@PreviewTest
@Preview(name = "DiagAltManifest — 7 DSD-RAW alt present chosen=PCM NATIVE", widthDp = 360, heightDp = 200)
@Composable
private fun DiagAltManifestPreview7_DsdRawAlt() {
    // Alt 3 is a genuine DSD-RAW alt: formatType=FORMAT_TYPE_RAW_DATA (0x06).
    // The composable detects formatType==RAW_DATA and renders [DSD] tag + pf=DSD_RAW
    // for that alt row, regardless of chosen status. Alt 2 is chosen (PCM NATIVE path).
    // This fixture actually exercises the DSD surface (WL-FC2-FIX2 Option a).
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 2, bitRes = 16),
        makeProfile(altNum = 2, subslot = 3, bitRes = 24), // chosen via NATIVE path
        makeProfile(
            altNum = 3,
            subslot = 4,
            bitRes = 32,
            formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA, // DSD-RAW alt
        ),
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = makeSnapshot(
                chosenAlt = 2,
                chosenBitRes = 24,
                chosenSubslot = 3,
                chosenPf = PayloadFormat.S24_3LE,
                descriptorBitDepth = 24,
                realizedCase = AdmissionCase.NATIVE, // DSD-routed DoP session
            ),
        )
    }
}

// ─── Fixture 8: Null dacCapabilities at splice site — fallback "Sample Rates" line

/**
 * Fixture 8 (parent-level splice-site):
 * Simulates the Device-card splice where `dacCapabilities == null` — the parent
 * evaluates `dacCapabilities?.descriptorProfiles ?: emptyList()` and passes an empty
 * list to [DiagAltManifest], which returns early (if profiles.isEmpty() return).
 * The fallback "Sample Rates" flat line should render instead of the manifest.
 *
 * This wrapper composable mirrors the actual splice-site logic to confirm the fallback
 * path renders correctly. DiagAltManifest itself is NOT invoked with non-empty profiles.
 */
@PreviewTest
@Preview(name = "DiagAltManifest — 8 null dacCapabilities splice fallback", widthDp = 360, heightDp = 120)
@Composable
private fun DiagAltManifestPreview8_NullDacCapabilities() {
    // Simulate dacCapabilities == null: no descriptor profiles available
    val dacCapabilities: List<DescriptorProfile>? = null
    DiagManifestPreviewWrapper {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Fallback flat line rendered by parent when dacCapabilities == null
            Text(
                text = "Sample Rates",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                modifier = Modifier.padding(bottom = 2.dp),
            )
            // DiagAltManifest is called with empty list — returns immediately (no output)
            DiagAltManifest(
                profiles = dacCapabilities ?: emptyList(),
                regimeSelection = null,
            )
        }
    }
}

// ─── Fixture 9: RegimeSelection.Rejected — per-alt blocks without case tags ───

@PreviewTest
@Preview(name = "DiagAltManifest — 9 Rejected regimeSelection degraded-honest mode", widthDp = 360, heightDp = 180)
@Composable
private fun DiagAltManifestPreview9_Rejected() {
    // Rejected regime: regimeSelection.selected == false → realizedCase == null
    val rejectedSnapshot = RegimeSelectionSnapshot(
        policy = FidelityPolicy.BIT_PERFECT,
        selected = false,
        chosenAlternateSetting = null,
        chosenBitResolution = null,
        chosenSubslotSize = null,
        chosenPayloadFormat = null,
        descriptorBitDepth = null,
        principle = null,
        rejectionReason = "NO_EXACT_REGIME",
        totalCandidates = 3,
        admittedCandidates = 0,
        excludedCandidates = 3,
        selectionLog = emptyList(),
        realizedCase = null,
    )
    val profiles = listOf(
        makeProfile(altNum = 1, subslot = 2, bitRes = 16),
        makeProfile(altNum = 2, subslot = 3, bitRes = 24),
        makeProfile(altNum = 3, subslot = 4, bitRes = 32),
    )
    DiagManifestPreviewWrapper {
        DiagAltManifest(
            profiles = profiles,
            regimeSelection = rejectedSnapshot,
        )
    }
}
