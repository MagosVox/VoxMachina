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

package com.voxmachinaaudio.player.share

import android.graphics.Bitmap
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.common.SessionClipCounts
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.ChartaProvenance
import com.voxmachinaaudio.player.ui.viewmodel.ConvolverRowUiState
import com.voxmachinaaudio.player.ui.viewmodel.PipelineCardRowsState

/**
 * The frozen snapshot behind one share card.
 *
 * Taken at the tap, from the flows the screen's Pipeline Card reads (USB: the static
 * tier and the pipeline rows; Heretical: [diag]'s `HereticalDiagnostics`). The card
 * mirrors the screen and adds nothing to the engine or its diagnostics: this holds what
 * the screen holds at that moment, plus the playing track's title, artist, album and
 * [song], the one-shot [provenance] read, a software [cover], and the prerendered
 * [barcodeBitmap].
 *
 * The USB/Heretical choice is read from [diag], never from the live flow.
 */
internal data class ShareWitnessSnapshot(
    val diag: PipelineDiagnostics,
    val source: SourceMetadata?,
    val render: RenderTruth?,
    val device: DeviceDiagnostics?,
    val resamplerConfig: ResamplerConfiguration?,
    val eq: EqDiagnostics?,
    val networkTranscodingVerdict: TranscodingVerdict?,
    val clipCounts: SessionClipCounts?,
    val convolverRowUiState: ConvolverRowUiState,
    val pipelineCardRowsState: PipelineCardRowsState,
    val integrity: IntegrityDigest?,
    /** The library row of the playing track, null for a network track; the Assay and the Charta read it. */
    val song: Song?,
    val title: String,
    val artist: String,
    val album: String,
    /** The Charta's one-shot read for [song], null when absent. */
    val provenance: ChartaProvenance?,
    /** The cover, decoded in software (never hardware), or null when the track has none. */
    val cover: Bitmap?,
    /** The barcode's bars, prerendered, or null when the declared digits do not encode. */
    val barcodeBitmap: Bitmap?,
    /** The barcode's digits (bars' human-readable row), or null with [barcodeBitmap]. */
    val barcodeDigits: String?,
)

/**
 * A snapshot with its Source Details, ready for the Activity to capture (the craft's owner, [ShareWitnessCraft], finishes
 * and saves the card). [assay] is the sealed Assay of [ShareWitnessSnapshot.song], or null (a network track, a failed or
 * unfinished measurement): the card then has no section IV. [struckAtMillis] is the stamp's instant: the tap's
 * read through [ShareWitnessCraft]'s clock. A capture stopped by the Activity re-pends this very
 * request, by identity, stamp and all.
 */
internal class ShareRenderRequest(
    val snapshot: ShareWitnessSnapshot,
    val assay: AssayResult?,
    val struckAtMillis: Long,
)

/**
 * The craft's one state, owned by the process-lived [ShareWitnessCraft]:
 * idle; crafting (snapshot, Assay, prerender); pending (posted for the resumed Activity); rendering (taken by the
 * Activity with one compare-and-set from pending, and held through the capture and then the finish and the write, so a
 * capture the Activity stops is re-pended as the same [request]). Share is greyed in place while it is anything but
 * [Idle], so no second craft overlaps.
 */
internal sealed interface ShareCraft {
    data object Idle : ShareCraft
    data object Crafting : ShareCraft
    class Pending(val request: ShareRenderRequest) : ShareCraft
    class Rendering(val request: ShareRenderRequest) : ShareCraft
}
