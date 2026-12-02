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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.common.FidelityPolicy

/**
 * Diagnostic projection of [RegimeSelection] for the static tier.
 *
 * Immutable snapshot — created once at session open, never mutated.
 *
 * Charter Laws:
 * - T1 (Static tier): established at session open, immutable for session lifetime.
 * - D2 (Nullable fields for absent data): chosen* fields null when Rejected.
 * - D3 (Enum types for classified states): policy is enum; principle and
 *   rejectionReason projected as String for serialization boundary.
 * - P4 (No fabrication): absent > fabricated. Unknown = null.
 * - I.7 (Diagnostics are part of the design): [selectionLog] carries full
 *   admission + ranking reasoning for trial report consumption.
 */
data class RegimeSelectionSnapshot(
    val policy: FidelityPolicy,
    val selected: Boolean,
    val chosenAlternateSetting: Int?,
    val chosenBitResolution: Int?,
    val chosenSubslotSize: Int?,
    val chosenPayloadFormat: String?,
    val descriptorBitDepth: Int?,
    val principle: String?,
    val rejectionReason: String?,
    val totalCandidates: Int,
    val admittedCandidates: Int,
    val excludedCandidates: Int,
    /** Full admission + ranking reasoning log. */
    val selectionLog: List<String>,
    /**
     * Which Faithful Container family admission predicate fired for the chosen regime,
     * or [AdmissionCase.NATIVE] for non-Faithful-Container paths (WIDE/SOURCE_MATCHING
     * native, DSD-RAW, DoP, tight-pack without an applicable predicate).
     *
     * Null when [selected] is false (Rejected) — no regime was produced.
     *
     * Populated by [RegimeSelectionSnapshot.from] from [TransportRegime.realizedCase].
     * Consumed by [DiagAltManifest] in AdvancedDiagnosticsScreen to render bracketed
     * case tags and the EFFECTIVE override block. WL-FC2.
     */
    val realizedCase: AdmissionCase?,
) {
    companion object {
        fun from(selection: RegimeSelection): RegimeSelectionSnapshot = when (selection) {
            is RegimeSelection.Selected -> RegimeSelectionSnapshot(
                policy = selection.policy,
                selected = true,
                chosenAlternateSetting = selection.regime.alternateSetting,
                chosenBitResolution = selection.regime.bitResolution,
                chosenSubslotSize = selection.regime.subslotSize,
                chosenPayloadFormat = selection.regime.payloadFormat.name,
                descriptorBitDepth = selection.regime.descriptorBitDepth,
                principle = selection.principle.name,
                rejectionReason = null,
                totalCandidates = selection.candidateCount,
                admittedCandidates = selection.admittedCount,
                excludedCandidates = selection.excludedCount,
                selectionLog = selection.selectionLog,
                realizedCase = selection.regime.realizedCase,
            )
            // Note: Rejected does not carry separate admittedCount/excludedCount.
            // For admission rejections, all candidates were excluded.
            // For BIT_PERFECT gate rejections, some candidates passed admission
            // but were eliminated by the bit-depth gate — the selectionLog
            // carries per-candidate detail. This approximation is acceptable.
            is RegimeSelection.Rejected -> RegimeSelectionSnapshot(
                policy = selection.policy,
                selected = false,
                chosenAlternateSetting = null,
                chosenBitResolution = null,
                chosenSubslotSize = null,
                chosenPayloadFormat = null,
                descriptorBitDepth = null,
                principle = null,
                rejectionReason = selection.reason.name,
                totalCandidates = selection.candidateCount,
                admittedCandidates = 0,
                excludedCandidates = selection.candidateCount,
                selectionLog = selection.selectionLog,
                realizedCase = null, // No regime produced; no case to report. D2.
            )
        }
    }
}
