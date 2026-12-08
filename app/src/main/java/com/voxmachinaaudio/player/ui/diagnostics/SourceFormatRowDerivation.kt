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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.common.SampleEncoding

/**
 * Render-seam derivation of the Pipeline Peek's Format row
 * ("<codec> · <depth> · <rate>"), shared by the engine card and the heretical card.
 *
 * Pure function over plain values so it can be tested without Compose. The encoding is a
 * witness of the live decoder; it changes the rendered string only.
 */
object SourceFormatRowDerivation {

    /**
     * Builds the Format row value.
     *
     * - [encoding] null: the row with no encoding word
     *   ("<codec> · <N>-bit | <kbps> kbps · <rate>").
     * - [encoding] non-null and [bitDepth] present: the depth part gains the word, in parity with
     *   the output side's `encodingDisplayLabel` ("32-bit float", "24-bit integer"), and a codec label
     *   beginning "PCM" (any case, so "PCM_F64LE" too) reads "PCM".
     * - [encoding] non-null but [bitDepth] missing: nothing is added and the codec is not
     *   relabelled; a witnessed encoding without a depth shows nothing.
     *
     * @param codecLabel the codec label as the Peek already holds it.
     * @param bitDepth source bit depth, or null for lossy/unknown (the kbps branch).
     * @param bitrateKbps bitrate for the kbps branch; null renders "—".
     * @param rateLabel the already formatted sample rate.
     */
    fun formatRow(
        codecLabel: String,
        bitDepth: Int?,
        bitrateKbps: Int?,
        rateLabel: String,
        encoding: SampleEncoding?,
    ): String {
        if (bitDepth == null) return "$codecLabel · ${bitrateKbps ?: "—"} kbps · $rateLabel"
        val word = when (encoding) {
            SampleEncoding.FLOAT -> " float"
            SampleEncoding.INTEGER -> " integer"
            null -> ""
        }
        val codec = if (encoding != null && codecLabel.startsWith("PCM", ignoreCase = true)) "PCM" else codecLabel
        return "$codec · $bitDepth-bit$word · $rateLabel"
    }
}
