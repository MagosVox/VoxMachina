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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * The snapshot seat's last reading of the modulator-cost watch: what
 * the typed voice judged, published beside the policy so the export carries the figures a field
 * report needs. NOT render truth: it describes the watch, not the stream's format. Session-scoped (cleared
 * with the session); republished at most about once a second (a change of [verdict] or [gated]
 * publishes at once).
 *
 * [verdict] is a stable label (`HEALTHY`, `COST_STARVATION`, `UNCERTAIN_STARVATION:<CAUSE>`); [gated]
 * says the startup or seek window held the watch back; [samples] and [spanMs] describe the window
 * judged; [busyFraction] is modulator time over the span the decoder did not take; [decoderShare] is
 * decoder time over the span. A figure is null when the window had no span to measure.
 *
 * [overloads], [clips] and [nonFinite] are the SESSION-cumulative loop-event totals (every reader this
 * session has had, summed): loop-stability resets, loop steps the input clamp held at its limit, and
 * non-finite samples replaced with zero. They are the counts the typed confessions (E19, and E41's
 * non-finite arm) deliberately leave out of their text; the clip count has no typed confession, so this
 * is where it is counted.
 */
data class ModulatorWatchDiagnostics(
    val verdict: String,
    val gated: Boolean,
    val samples: Int,
    val spanMs: Long,
    val busyFraction: Double?,
    val decoderShare: Double?,
    val overloads: Long,
    val clips: Long,
    val nonFinite: Long,
)

/**
 * The pre-admission witness of one modulated launch's first fill: how long the fill took
 * ([fillElapsedMs], -1 when no figure exists), whether the fill latch timed out ([timedOut]), the
 * modulator's load and the verdict label. Kept across a session reset: it is the record a refused
 * admission leaves behind, overwritten by the next launch's.
 *
 * [modulatorLoad] is the load the VERDICT USED, when the verdict reached the load test (coda C4;
 * `diag.Dev1`: every exported field traces to what was used); a verdict that returned at an early exit
 * (decoder zero reads, nothing produced, no fill target or figure) never read it, and the figure
 * printed then is the same derivation (null when nothing was produced), unused. [loadWindow] names the window it was measured over: `STEADY_EXCLUDING_WARMUP` (the fill
 * after the unit's first 200 ms of warm-up) or `WHOLE_FILL` (no steady-state figure existed, so the
 * overrun-conjoined fallback judged the whole fill). Both are null when nothing was produced.
 * [wholeFillLoad] is the whole fill's load (warm-up included), kept beside it for the reader who wants the
 * cold figure; it is never what the verdict used unless [loadWindow] is `WHOLE_FILL`.
 */
data class ModulatorAdmissionDiagnostics(
    val verdict: String,
    val fillElapsedMs: Long,
    val timedOut: Boolean,
    val modulatorLoad: Double?,
    val loadWindow: String? = null,
    val wholeFillLoad: Double? = null,
)
