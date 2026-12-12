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

package com.voxmachinaaudio.player.ui.screens.studio

import com.voxmachinaaudio.player.ui.util.formatDb

/**
 * The honesty readout's pure composition arithmetic: UI arithmetic over two
 * already-shipped values, no render-path DSP.
 *
 * Two inputs, both reused, neither computed fresh here:
 * - [sourceTruePeakDbtp]: the persisted, offline per-track true-peak
 *   measurement ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.truePeakDbtp],
 *   read via [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.sourceTruePeakDbtp]
 *   — the SAME DAO field [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.measuredSourceProvenance]
 *   already reads). Nullable — unassayed tracks have no stored row.
 * - [eqPeakGainDb]: the shipped analytic worst-case EQ gain
 *   ([com.voxmachinaaudio.player.engine.dsp.EqProcessor.peakGainDb], surfaced
 *   via [com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics.peakGainDb]).
 *
 * [headroomDb] ([com.voxmachinaaudio.player.engine.dsp.EqConfiguration.userHeadroomDb])
 * is ALWAYS available (a stored policy value, not a processor diagnostic) —
 * unlike the true-peak estimate, it never falls back to "—".
 *
 * BINDING honesty discipline:
 * the composed value is an UPPER-BOUND ESTIMATE, never a live post-EQ
 * measurement — the label MUST read "est." and MUST NOT claim exactness.
 * When [sourceTruePeakDbtp] is null, the true-peak term renders "—" — never
 * a fabricated number.
 */

/**
 * `sourceTruePeakDbtp + eqPeakGainDb` — the estimated post-EQ true peak,
 * upper-bound (worst-case EQ gain, not per-band-summed or measured).
 * `null` when the source is unassayed — propagates, never substitutes 0.
 */
internal fun estimatedPostEqTruePeakDbtp(
    sourceTruePeakDbtp: Double?,
    eqPeakGainDb: Float,
): Double? = sourceTruePeakDbtp?.plus(eqPeakGainDb.toDouble())

/** "−1.2 dBTP" (one decimal with the typographic minus, the same figure form as
 *  [com.voxmachinaaudio.player.audio.assay.AssayRowFormat.truePeakRowValue]) or "—" when
 *  [sourceTruePeakDbtp] is null.
 *
 *  Formats through [formatDb], which uses `Locale.ROOT` and not the device locale: a bare
 *  `String.format` renders a comma decimal separator ("-1,2") on comma-decimal locales,
 *  which is a fabrication-adjacent defect on a fidelity-truth numeric readout — the
 *  decimal point is load-bearing, not cosmetic. */
internal fun formatEstimatedTruePeak(
    sourceTruePeakDbtp: Double?,
    eqPeakGainDb: Float,
): String {
    val estimate = estimatedPostEqTruePeakDbtp(sourceTruePeakDbtp, eqPeakGainDb) ?: return "—"
    return "${formatDb(estimate)} dBTP"
}

/** "−4.0 dB" — one decimal, always present (never "—"; headroom is a policy value, not a
 *  measurement). Formats through [formatDb], same rationale as [formatEstimatedTruePeak]. */
internal fun formatHeadroom(headroomDb: Float): String = "${formatDb(headroomDb)} dB"

/**
 * The full top-center readout string: `est. true-peak <value> · headroom <value>`.
 * The "est." token is load-bearing — this
 * surface must never read as an exact live measurement.
 */
internal fun studioHonestyReadoutText(
    sourceTruePeakDbtp: Double?,
    eqPeakGainDb: Float,
    headroomDb: Float,
): String {
    val truePeakText = formatEstimatedTruePeak(sourceTruePeakDbtp, eqPeakGainDb)
    val headroomText = formatHeadroom(headroomDb)
    return "est. true-peak $truePeakText · headroom $headroomText"
}
