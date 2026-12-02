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

package com.voxmachinaaudio.player.audio.assay

/** The Assay reveal's four sections, in screen order; [title] is the section's header text. */
internal enum class AssayRowSection(val title: String) {
    RESOLUTION("Resolution & Bandwidth"),
    DYNAMICS("Dynamics & Levels"),
    CHANNELS("Channels"),
    INTEGRITY("Integrity"),
}

/**
 * One row of the Assay reveal: its [section], [label], formatted [value] (null when the datum could not be
 * measured: the screen shows "—"), and its (i) dialog ([dialogTitle] and [dialogBody], both null for a
 * withheld DSD row, which has no dialog).
 */
internal data class AssayRowEntry(
    val section: AssayRowSection,
    val label: String,
    val value: String?,
    val dialogTitle: String? = null,
    val dialogBody: String? = null,
)

/** The value of every withheld row of a DSD source (the PCM idiom does not apply to a 1-bit source). */
internal const val ASSAY_DSD_WITHHELD_VALUE = "— not applicable to DSD"

/**
 * The Assay reveal's rows as ONE pure list, read by the Charta's [com.voxmachinaaudio.player.ui.components.AssayReveal]
 * and by the Share card, which therefore show the same text in the same
 * order (the Charta's own order: the four sections, each in its screen order). Pure formatting over
 * [AssayRowFormat] and [AssayDialogCopy]; a DSD source yields the same labels, every one withheld
 * ([ASSAY_DSD_WITHHELD_VALUE], no dialog), because the time-domain formatters are caller-guarded for DSD (they
 * would print a class default as a measurement; see [AssayRowFormat]).
 */
internal fun assayRows(result: AssayResult, sampleRateHz: Int?): List<AssayRowEntry> {
    if (result.isDsd) {
        return dsdWithheldLabels.map { (section, label) ->
            AssayRowEntry(section, label, ASSAY_DSD_WITHHELD_VALUE)
        }
    }
    val r = AssayRowSection.RESOLUTION
    val d = AssayRowSection.DYNAMICS
    val c = AssayRowSection.CHANNELS
    val i = AssayRowSection.INTEGRITY
    return listOf(
        AssayRowEntry(
            r, "Resolution", AssayRowFormat.effectiveBitDepthRowValue(result), "Effective Resolution",
            // declaredBits = null is deliberate-but-incomplete, not unwired-by-accident: declared-context
            // enrichment (reaching back to Song/SourceMetadata) is a carried follow-up — see
            // AssayDialogCopy.effectiveBitDepth KDoc's DO-NOT note on SourceMetadata.bitsPerSample being
            // SINK/output truth, not declared source truth (a careless wire here would be a fidelity lie).
            // The padding/quiet-master hedge fires unconditionally whenever strictBits > floorBits, so the
            // dialog stays honest without it.
            AssayDialogCopy.effectiveBitDepth(
                strictBits = result.effectiveBitDepthStrict,
                floorBits = result.effectiveBitDepthFloor,
                declaredBits = null,
            ),
        ),
        AssayRowEntry(
            r, "Bandwidth", AssayRowFormat.effectiveBandwidthRowValue(result), "Effective Bandwidth",
            AssayDialogCopy.effectiveBandwidth(edgeHz = result.spectralEdgeHz, floorDbfs = result.spectralEdgeFloorDbfs),
        ),
        AssayRowEntry(
            r, "Spectral Edge", AssayRowFormat.spectralEdgeRowValue(result), "Spectral Edge",
            AssayDialogCopy.spectralEdge(result.spectralEdgeHz),
        ),
        AssayRowEntry(r, "Noise Floor", AssayRowFormat.noiseFloorRowValue(result), "Noise Floor", AssayDialogCopy.noiseFloor()),
        AssayRowEntry(d, "Peak", AssayRowFormat.peakRowValue(result), "Peak Level", AssayDialogCopy.peak()),
        AssayRowEntry(d, "RMS", AssayRowFormat.rmsRowValue(result), "RMS Level", AssayDialogCopy.rms()),
        AssayRowEntry(d, "DR (crest)", AssayRowFormat.crestFactorRowValue(result), "DR (Crest Factor)", AssayDialogCopy.crestFactor()),
        AssayRowEntry(d, "Loudness", AssayRowFormat.integratedLoudnessRowValue(result), "Integrated Loudness (LUFS)", AssayDialogCopy.integratedLoudness()),
        AssayRowEntry(d, "Range (LRA)", AssayRowFormat.loudnessRangeRowValue(result), "Loudness Range", AssayDialogCopy.loudnessRange()),
        AssayRowEntry(d, "True Peak", AssayRowFormat.truePeakRowValue(result), "True Peak", AssayDialogCopy.truePeak()),
        AssayRowEntry(d, "DC Offset", AssayRowFormat.dcOffsetRowValue(result), "DC Offset", AssayDialogCopy.dcOffset()),
        AssayRowEntry(c, "Channel Content", AssayRowFormat.monoInStereoRowValue(result), "Monaural Content", AssayDialogCopy.monoInStereo()),
        AssayRowEntry(c, "Phase", AssayRowFormat.phaseRowValue(result), "Phase", AssayDialogCopy.phase()),
        AssayRowEntry(c, "Correlation", AssayRowFormat.correlationRowValue(result), "Inter-Channel Correlation", AssayDialogCopy.correlation()),
        AssayRowEntry(i, "Clipping", AssayRowFormat.clippingRowValue(result), "Clipping", AssayDialogCopy.clipping()),
        AssayRowEntry(i, "Silence Padding", AssayRowFormat.silencePaddingRowValue(result, sampleRateHz), "Silence Padding", AssayDialogCopy.silencePadding()),
    )
}

private val dsdWithheldLabels: List<Pair<AssayRowSection, String>> = listOf(
    AssayRowSection.RESOLUTION to "Resolution",
    AssayRowSection.RESOLUTION to "Bandwidth",
    AssayRowSection.RESOLUTION to "Spectral Edge",
    AssayRowSection.RESOLUTION to "Noise Floor",
    AssayRowSection.DYNAMICS to "Peak",
    AssayRowSection.DYNAMICS to "RMS",
    AssayRowSection.DYNAMICS to "DR (crest)",
    AssayRowSection.DYNAMICS to "Loudness",
    AssayRowSection.DYNAMICS to "Range (LRA)",
    AssayRowSection.DYNAMICS to "True Peak",
    AssayRowSection.DYNAMICS to "DC Offset",
    AssayRowSection.CHANNELS to "Channel Content",
    AssayRowSection.CHANNELS to "Phase",
    AssayRowSection.CHANNELS to "Correlation",
    AssayRowSection.INTEGRITY to "Clipping",
    AssayRowSection.INTEGRITY to "Silence Padding",
)
