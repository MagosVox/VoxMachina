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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.FidelityChevron
import com.voxmachinaaudio.player.data.FidelityTier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.BadgeDspActive
import com.voxmachinaaudio.player.ui.theme.BadgeLosslessProcessing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * JVM unit tests for the pure formatting/mapping helpers backing [FidelityStamp] —
 * Rite of the Witnessed Shelf, Gate 2 (the Shelf Stamp).
 *
 * These are the UI-side reuse-anchor formatters relocated here by rev1.2's layering
 * refinement (`data/` carries structured [FidelityValue] only; string formatting is a
 * Gate 2 concern). Pure functions — no Compose runtime required, so covered directly
 * on plain JVM per the codebase's `ui/components` pure-logic-test convention (see
 * sibling `EncodingDisplayLabelTest.kt`).
 *
 * The Compose rendering shape itself (null → no node, tier → color, chevron → glyph +
 * muted tone, right-justified intrinsic-width slot) is covered by the screenshot-test
 * previews in `FidelityStampPreviews.kt` (screenshotTest source set) per each tier + each
 * chevron state, matching the codebase's existing screenshot-harness-for-visual-shape /
 * JVM-test-for-pure-logic split (cf. `SanctumShareCardStructuralInvariantTest.kt`).
 *
 * Citation: `memory/proposed/campaign_rite_of_the_witnessed_shelf.md` §Gate 2 Tests.
 */
class FidelityStampTest {

    // ── formatFidelityValue — Lossless ──────────────────────────────────────────

    @Test
    fun lossless_formatsAsDepthDotRate() {
        assertEquals(
            "24-bit · 96 kHz",
            formatFidelityValue(FidelityValue.Lossless(bitDepth = 24, sampleRateHz = 96000)),
        )
    }

    @Test
    fun lossless_nonIntegerKhzRate_oneDecimal() {
        assertEquals(
            "16-bit · 44.1 kHz",
            formatFidelityValue(FidelityValue.Lossless(bitDepth = 16, sampleRateHz = 44100)),
        )
    }

    // ── formatFidelityValue — DSD ────────────────────────────────────────────────

    @Test
    fun dsd_dsd64_resolvesDisplayName() {
        assertEquals(
            "DSD64",
            formatFidelityValue(FidelityValue.Dsd(rateHz = 2_822_400)),
        )
    }

    @Test
    fun dsd_dsd256_resolvesDisplayName() {
        assertEquals(
            "DSD256",
            formatFidelityValue(FidelityValue.Dsd(rateHz = 11_289_600)),
        )
    }

    @Test
    fun dsd_unrecognizedRate_degradesToGenericDsdLabel() {
        // Defensive path: should not occur for witnessed tracks (DsdRate.fromBitRateHz
        // is keyed off the same witnessed rate at ingest), but must never crash or
        // render blank.
        assertEquals(
            "DSD",
            formatFidelityValue(FidelityValue.Dsd(rateHz = 1_234_567)),
        )
    }

    // ── formatFidelityValue — Lossy ──────────────────────────────────────────────

    @Test
    fun lossy_mp3_formatsAsCodecName() {
        assertEquals(
            "MP3",
            formatFidelityValue(FidelityValue.Lossy(mimeType = "audio/mpeg")),
        )
    }

    @Test
    fun lossy_aacInMp4Container_formatsAsAacNotContainer() {
        // Linguistica P0 (rev1) — codec name, never the container envelope.
        assertEquals(
            "AAC",
            formatFidelityValue(FidelityValue.Lossy(mimeType = "audio/mp4")),
        )
    }

    @Test
    fun lossy_emptyMimeType_degradesToGenericLossyLabel() {
        // Punch-list #6 — a null-mime lossy track classifies as Lossy(""); formatLabel("")
        // falls through to its else-branch and yields blank. Must degrade to "Lossy", never
        // render an empty stamp.
        assertEquals(
            "Lossy",
            formatFidelityValue(FidelityValue.Lossy(mimeType = "")),
        )
    }

    // ── colorForTier ─────────────────────────────────────────────────────────────

    @Test
    fun tierColor_lossy_isDspActiveBlue() {
        assertEquals(BadgeDspActive, colorForTier(FidelityTier.LOSSY))
    }

    @Test
    fun tierColor_standardLossless_isLosslessProcessingCream() {
        assertEquals(BadgeLosslessProcessing, colorForTier(FidelityTier.STANDARD_LOSSLESS))
    }

    @Test
    fun tierColor_hiResOrDsd_isBitPerfectAmber() {
        assertEquals(BadgeBitPerfect, colorForTier(FidelityTier.HIRES_OR_DSD))
    }

    // ── accessibleFidelityLabel — Gate 2 audit fixup (Linguistica P1) ──────────────

    @Test
    fun accessibleLabel_losslessWithChevron_singleSpacesOnly() {
        // Guards against the bare '·'-glyph replace regression: that left the flanking
        // spaces in place and produced a triple space ("24-bit   96 kHz"). The fix
        // replaces the full " · " delimiter, yielding single spaces throughout.
        val stampText = formatFidelityValue(FidelityValue.Lossless(bitDepth = 24, sampleRateHz = 96000))
        val label = accessibleFidelityLabel(stampText, FidelityChevron.DOWN)
        assertEquals("24-bit 96 kHz, some lower-fidelity tracks", label)
        assertFalse("accessible label must not contain a double space", label.contains("  "))
    }

    @Test
    fun accessibleLabel_losslessNoChevron_singleSpacesOnly() {
        val stampText = formatFidelityValue(FidelityValue.Lossless(bitDepth = 16, sampleRateHz = 44100))
        val label = accessibleFidelityLabel(stampText, FidelityChevron.NONE)
        assertEquals("16-bit 44.1 kHz", label)
        assertFalse("accessible label must not contain a double space", label.contains("  "))
    }

    // ── glyphForChevron ──────────────────────────────────────────────────────────

    @Test
    fun chevron_none_isEmptyGlyph() {
        assertEquals("", glyphForChevron(FidelityChevron.NONE))
    }

    @Test
    fun chevron_up_isUpGlyph() {
        assertEquals("▴", glyphForChevron(FidelityChevron.UP))
    }

    @Test
    fun chevron_down_isDownGlyph() {
        assertEquals("▾", glyphForChevron(FidelityChevron.DOWN))
    }

    @Test
    fun chevron_both_isBothGlyphs() {
        assertEquals("▴▾", glyphForChevron(FidelityChevron.BOTH))
    }
}
