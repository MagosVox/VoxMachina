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

package com.voxmachinaaudio.player.ui.viewmodel

/**
 * The heretical stage truth as ONE export line: every figure the readout and the
 * Pipeline Card state, from the same [HereticalStageTruth], so the export, the card and the line cannot disagree. Null in, null out (silence is data). Kept beside, not in,
 * `BenedictionReadout.kt`, whose literals are the listener's words: this line is an export key, not a sentence.
 */
internal fun hereticalStageExportSummary(t: HereticalStageTruth?): String? {
    t ?: return null
    return "active=${t.active} liftDb=${t.liftDb} netLevelDb=${t.netLevelDb} returnedDb=${t.returnedDb} reachesTarget=${t.reachesTarget} upperLiftDb=${t.upperLiftDb} " +
        "synthesisCornerHz=${t.synthesisCornerHz} shaping=${t.shaping} " +
        "dryReason=${t.dryReason} builtNotch=${t.builtNotch}"
}

/** The room a heretical session's convolver was built with, for the card, the DSP screen and the export. */
internal data class HereticalRoom(
    val taps: Int,
    val rateHz: Int,
    val fileFrames: Int,
    val fileRateHz: Int,
    val kept: com.voxmachinaaudio.player.engine.dsp.IrKeptRoom,
)

/** The room of a heretical frame; null for any other frame and for a session without one. */
internal fun hereticalRoomOf(diag: com.voxmachinaaudio.player.common.PipelineDiagnostics?): HereticalRoom? {
    val snap = (diag as? com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics)?.snapshot ?: return null
    val taps = snap.convolverIrTaps ?: 0
    val rateHz = snap.convolverIrRateHz ?: 0
    val fileFrames = snap.convolverIrFileFrames ?: 0
    val fileRateHz = snap.convolverIrFileRateHz ?: 0
    val kept = com.voxmachinaaudio.player.engine.dsp.irKeptRoom(fileFrames, fileRateHz, taps, rateHz) ?: return null
    return HereticalRoom(taps, rateHz, fileFrames, fileRateHz, kept)
}

/** [HereticalRoom] as one export line; null in, null out. */
internal fun hereticalRoomExportSummary(r: HereticalRoom?): String? =
    r?.let { "taps=${it.taps} rateHz=${it.rateHz} keptMs=${it.kept.keptMs} fileMs=${it.kept.fileMs}" }
