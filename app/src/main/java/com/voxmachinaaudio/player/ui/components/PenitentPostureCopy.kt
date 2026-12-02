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

import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase

/**
 * Pure copy resolution for the PENITENT POSTURE sub-line and the GRANTED opacity disclosure.
 *
 * Extracted from `HereticalPipelineCard` so the truth-critical mapping is exercised directly by a
 * unit test against the REAL production function (no re-modelled predicate; the composable
 * calls these).
 */

/** Sentence-case fragment naming the structured refusal reason (capitalization discipline: the
 *  POSTURE sub-line reads as a sentence). Every variant is named; none collapses to a generic word
 *  except the genuinely-internal [AAudioRefusalReason.INTERNAL]. */
internal fun penitentDeniedReasonLabel(reason: AAudioRefusalReason): String = when (reason) {
    is AAudioRefusalReason.RATE_NOT_HONORED       -> "Output would not accept the source rate"
    is AAudioRefusalReason.INVALID_FORMAT         -> "Format not supported"
    is AAudioRefusalReason.UNAVAILABLE            -> "Resource unavailable"
    is AAudioRefusalReason.ROUTE_INELIGIBLE       -> "Route ineligible for the exclusive stream"
    is AAudioRefusalReason.RECONNECT_EXHAUSTED    -> "Reconnect attempts exhausted"
    is AAudioRefusalReason.AUDIOTRACK_OPEN_FAILED -> "No transport available"
    is AAudioRefusalReason.DEVICE_NOT_CONNECTED   -> "No wired device connected"
    is AAudioRefusalReason.INTERNAL               -> "Internal error"
    is AAudioRefusalReason.Other                  -> "Platform error ${reason.code}"
}

/**
 * Phase suffix appended to the reason — surfaced ONLY when it adds information.
 *
 * [RefusalPhase.OPEN_TIME] is the unmarked baseline (empty suffix): most denials occur at open, and
 * structural reasons like [AAudioRefusalReason.ROUTE_INELIGIBLE] never reach open at all, so
 * appending "— at open" to them is both clumsy and false. The notable phases — a failure DURING
 * startup, a loss MID-SESSION, or a terminal fallback — are the ones worth naming.
 */
internal fun penitentRefusalPhaseSuffix(phase: RefusalPhase): String = when (phase) {
    RefusalPhase.OPEN_TIME   -> ""
    RefusalPhase.COMMITTING  -> " during startup"
    RefusalPhase.MID_SESSION -> " mid-session"
    RefusalPhase.Fallback    -> " — playback stopped"
}

/** Full DENIED sub-line: a sentence-case reason with the phase appended only when informative,
 *  e.g. "Output would not accept the source rate", "Output would not accept the source rate mid-session",
 *  "Internal error during startup",
 *  "Route ineligible for the exclusive stream" (no phase — structurally pre-open). */
internal fun penitentDeniedSubLine(reason: AAudioRefusalReason, phase: RefusalPhase): String =
    penitentDeniedReasonLabel(reason) + penitentRefusalPhaseSuffix(phase)

/**
 * Terse GRANTED opacity-row label, branched on the framework-conversion disqualifier.
 * - `2` (diverged) → WITNESSED-NEGATIVE: the mixer is provably in the path.
 * - `0`/`1` (unknown / matched) → OPAQUE: mixer bypass is unwitnessable in this NDK, so we confess
 *   the path past the buffer rather than claim a bypass we cannot prove.
 */
internal fun penitentGrantedOpacityLabel(frameworkConversion: Int): String =
    if (frameworkConversion == 2) "Mixer in the path — system converting"
    else "Exclusive stream — path past the buffer unwitnessed"

/**
 * Terse NATIVE opacity-row label for the SHARED-native tier.
 * The mixer is structurally in the path (SHARED stream), so — unlike the exclusive tier — there is no
 * bypass to confess as opaque. What is witnessed is the rate; the path beyond the Engine's hand-off is
 * not. No "accepted by the output" / no "contamination-free" / no "bit-perfect" — all over-imply DAC
 * delivery. Aligned to the engine's existing opacity register ("unwitnessed").
 */
internal fun penitentNativeOpacityLabel(): String =
    "Native rate — path past the mixer unwitnessed"
