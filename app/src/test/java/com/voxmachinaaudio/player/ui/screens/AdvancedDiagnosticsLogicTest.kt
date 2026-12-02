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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM unit tests for the pure helper functions in `AdvancedDiagnosticsLogic.kt`.
 *
 * Rite of the Truthful Readout, Gate G1 (F8 + F9) — per §6 of the campaign document.
 *
 * Covers:
 * - [regimeLabel]: null (unclassified) vs. selected vs. genuinely rejected.
 * - [formatRateKHz]: integer-kHz vs. fractional-kHz formatting.
 */
class AdvancedDiagnosticsLogicTest {

    // -------------------------------------------------------------------------
    // regimeLabel
    // -------------------------------------------------------------------------

    private fun selectedSnapshot(): RegimeSelectionSnapshot = RegimeSelectionSnapshot(
        policy = FidelityPolicy.BIT_PERFECT,
        selected = true,
        chosenAlternateSetting = 1,
        chosenBitResolution = 24,
        chosenSubslotSize = 4,
        chosenPayloadFormat = "TYPE_I",
        descriptorBitDepth = 24,
        principle = "EXACT_MATCH",
        rejectionReason = null,
        totalCandidates = 3,
        admittedCandidates = 3,
        excludedCandidates = 0,
        selectionLog = emptyList(),
        realizedCase = null,
    )

    private fun rejectedSnapshot(): RegimeSelectionSnapshot = RegimeSelectionSnapshot(
        policy = FidelityPolicy.BIT_PERFECT,
        selected = false,
        chosenAlternateSetting = null,
        chosenBitResolution = null,
        chosenSubslotSize = null,
        chosenPayloadFormat = null,
        descriptorBitDepth = null,
        principle = null,
        rejectionReason = "NO_ADMISSIBLE_CANDIDATE",
        totalCandidates = 3,
        admittedCandidates = 0,
        excludedCandidates = 3,
        selectionLog = emptyList(),
        realizedCase = null,
    )

    @Test
    fun `regimeLabel null snapshot renders em dash not Rejected`() {
        assertEquals("—", regimeLabel(null))
    }

    @Test
    fun `regimeLabel selected snapshot renders Selected`() {
        assertEquals("Selected", regimeLabel(selectedSnapshot()))
    }

    @Test
    fun `regimeLabel genuinely rejected snapshot renders Rejected`() {
        assertEquals("Rejected", regimeLabel(rejectedSnapshot()))
    }

    // -------------------------------------------------------------------------
    // formatRateKHz
    // -------------------------------------------------------------------------

    @Test
    fun `formatRateKHz 44100 formats as 44 point 1 kHz`() {
        assertEquals("44.1 kHz", formatRateKHz(44_100))
    }

    @Test
    fun `formatRateKHz 48000 formats without decimal`() {
        assertEquals("48 kHz", formatRateKHz(48_000))
    }

    @Test
    fun `formatRateKHz 96000 formats without decimal`() {
        assertEquals("96 kHz", formatRateKHz(96_000))
    }

    @Test
    fun `formatRateKHz 192000 formats without decimal`() {
        assertEquals("192 kHz", formatRateKHz(192_000))
    }

    @Test
    fun `formatRateKHz zero formats without decimal`() {
        assertEquals("0 kHz", formatRateKHz(0))
    }
}
