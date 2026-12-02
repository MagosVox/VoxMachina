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

import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.SessionClipCounts
import java.util.Locale

/**
 * The ONE derivation of the resampler's
 * words from [ResamplerConfiguration]'s derived fields, shared by the Pipeline Card, the Advanced Diagnostics
 * screen and the diagnostics export so the three cannot drift. Every FIGURE is read from the configuration (which the
 * built resampler's description fills); none is a literal. Voice by text role (ui_canonical_registry section V): the
 * card's Filter row and the diagnostics lines are readouts and are plain; the confessions are elevated.
 */

/** The stage's kind, in words (`resampler_cascade.h` StageKind: 0 halfband up, 1 halfband down, 2 poly, 3 dft lowpass, 4 dft x2, 5 dft xN). */
internal fun ResamplerStageInfo.kindName(): String = when (kind) {
    0 -> "Halfband up"
    1 -> "Halfband down"
    2 -> "Polyphase $p/$q"
    3 -> "FFT lowpass"
    4 -> "FFT lowpass x2"
    5 -> "FFT x$p"
    else -> "Stage $kind"
}

/** "44.1 kHz", "48 kHz", "705.6 kHz": trailing zeros dropped. */
internal fun formatKhz(hz: Int): String =
    String.format(Locale.US, "%.3f", hz / 1000.0).trimEnd('0').trimEnd('.') + " kHz"

/** One line per stage: kind, taps (per phase for the polyphase), FFT block when there is one, and the stage's rates. */
internal fun ResamplerStageInfo.line(): String {
    val size = if (kind == 2) "$tapsPerPhase taps per phase ($taps in the table)" else "$taps taps"
    val blockPart = if (block > 0) " · FFT $block" else ""
    return "${kindName()} · $size$blockPart · ${formatKhz(rateInHz)} → ${formatKhz(rateOutHz)}"
}

private fun ResamplerConfiguration.sharpStage(): ResamplerStageInfo? = stages.firstOrNull { it.kind == 3 || it.kind == 4 || it.kind == 5 }

/**
 * The sharp stage's passband edge as a fraction of the pair's lower Nyquist, derived from its -6 dB point `cut`
 * (a fraction of the stage's own lower Nyquist `rateIn / 2`; `resampler_plan_rows.generated.h` ROW FORMAT):
 * `edge = cut * rateIn / nl - 1`, `nl = min(source, target) / 2`. Null when there is no sharp stage or the
 * figure does not lie in (0, 1].
 */
internal fun ResamplerConfiguration.passbandEdge(): Double? {
    val s = sharpStage() ?: return null
    val nl = minOf(sourceRateHz, targetRateHz) / 2.0
    if (s.cut <= 0.0 || nl <= 0.0) return null
    return (s.cut * s.rateInHz / nl - 1.0).takeIf { it > 0.0 && it <= 1.0 }
}

private fun runningMode(config: ResamplerConfiguration): ResamplerFilterMode? =
    runCatching { ResamplerFilterMode.valueOf(config.filterMode) }.getOrNull()

/** "Linear-phase cascade", "Minimum-phase cascade" or "Apodizing minimum-phase cascade", by the running mode. */
internal fun ResamplerConfiguration.cascadeName(): String = when (runningMode(this)) {
    ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL -> "Linear-phase cascade"
    ResamplerFilterMode.MINIMUM_PHASE -> "Minimum-phase cascade"
    ResamplerFilterMode.APODIZING -> "Apodizing minimum-phase cascade"
    null -> "Cascade"
}

/** "93 ms", "8.8 ms": milliseconds, one decimal under ten. */
internal fun formatMs(ms: Double): String =
    if (ms < 10.0) String.format(Locale.US, "%.1f ms", ms) else String.format(Locale.US, "%.0f ms", ms)

/**
 * The Pipeline Card's Filter row: the running mode's cascade, its sharp stage, its polyphase, its passband edge and
 * its block latency, every figure from the configuration. E.g.
 * `Linear-phase cascade · 1687-tap FFT stage + 28/phase polyphase · passband to 0.96 Nyquist · 93 ms block latency`.
 * With no description (a host without the native layer) the row names only the mode, claiming no figure.
 */
internal fun ResamplerConfiguration.filterRowText(): String {
    val modeLabel = runningMode(this)?.label
    if (!described || stages.isEmpty()) return modeLabel?.let { "$it · cascade" } ?: "Cascade"
    val parts = mutableListOf(cascadeName())
    val sharp = sharpStage()
    val poly = stages.firstOrNull { it.kind == 2 }
    val halfbands = stages.count { it.kind == 0 || it.kind == 1 }
    val body = buildList {
        if (sharp != null) add("${sharp.taps}-tap FFT stage")
        stages.firstOrNull { it.kind == 5 }?.let { add("${it.taps}-tap FFT x${it.p} stage") }
        if (poly != null) add("polyphase, ${poly.tapsPerPhase} taps per phase")
        if (halfbands > 0) add(if (halfbands == 1) "1 halfband" else "$halfbands halfbands")
    }
    if (body.isNotEmpty()) parts.add(body.joinToString(" + "))
    passbandEdge()?.let { parts.add("passband to ${String.format(Locale.US, "%.2f", it)} of the lower Nyquist") }
    if (blockLatencyMs > 0.0) parts.add("${formatMs(blockLatencyMs)} block latency")
    return parts.joinToString(" · ")
}

/** True for the two minimum-phase modes, whose passband and phase are DECLARED as measured (the linear-phase pair states them in its design). */
private fun ResamplerConfiguration.declaresFigures(): Boolean =
    described && runningMode(this).let { it == ResamplerFilterMode.MINIMUM_PHASE || it == ResamplerFilterMode.APODIZING }

private fun ResamplerConfiguration.declaredFigureParts(): List<String> = buildList {
    if (!passbandRippleDb.isNaN()) {
        add(if (passbandRippleDb < 0.0005) "ripple below 0.001 dB" else "ripple ${String.format(Locale.US, "%.3f", passbandRippleDb)} dB")
    }
    if (!minus3dBHz.isNaN()) add("−3 dB at ${String.format(Locale.US, "%.2f", minus3dBHz / 1000.0)} kHz")
    if (!phaseDeviationDeg.isNaN()) add("phase deviation ${String.format(Locale.US, "%.1f", phaseDeviationDeg)}°")
}

/**
 * The readout form (the card's Filter row, the diagnostics): the measured passband ripple, the −3 dB point and the phase deviation of
 * the running pair, declared as measured; "unmeasured for this pair" where the description holds none. Null for the other modes.
 */
internal fun ResamplerConfiguration.declaredFiguresReadout(): String? {
    if (!declaresFigures()) return null
    val parts = declaredFigureParts()
    return if (parts.isEmpty()) "unmeasured for this pair" else "measured: " + parts.joinToString(", ")
}

/** The picker's elevated form of [declaredFiguresReadout] (the figures belong to the running pair and mode). Null for the other modes. */
internal fun ResamplerConfiguration.declaredFiguresText(): String? {
    if (!declaresFigures()) return null
    val parts = declaredFigureParts()
    return if (parts.isEmpty()) "For the pair that plays, these figures are unmeasured."
    else "For the pair that plays, declared as measured: " + parts.joinToString(", ") + "."
}

/** A typed refusal in listener words, naming the track's rate pair (the refusal is pair-dependent). */
internal fun refusalReasonWords(reason: com.voxmachinaaudio.player.engine.policy.AdmissionReason): String =
    when (reason) {
        com.voxmachinaaudio.player.engine.policy.AdmissionReason.RESAMPLER_MEMORY_CEILING ->
            "for this track’s rate pair, the conversion would take more memory than the resampler may hold"
        else -> "for this track’s rate pair, the conversion could not be built"
    }

/**
 * The "kept" confession (the fact plain, the words elevated): the mode that RUNS differs from the one chosen, because
 * the change was refused. [reason] is the typed refusal in words ([refusalReasonWords]), when the refusal names one.
 */
internal fun keptModeLine(running: String, chosen: String, reason: String? = null): String {
    fun label(name: String) = runCatching { ResamplerFilterMode.valueOf(name).label }.getOrDefault(name)
    val why = reason?.let { " ($it)" } ?: ""
    return "The Engine kept ${label(running)}; the change to ${label(chosen)} was refused$why."
}

/**
 * The stored filter mode is a value the Engine does not know, and it plays in [fallback]
 * until the listener chooses another.
 */
internal fun persistedModeFallbackLine(raw: String, fallback: String): String {
    val fallbackLabel = runCatching { ResamplerFilterMode.valueOf(fallback).label }.getOrDefault(fallback)
    return "The stored filter mode “$raw” is not one the Engine knows; it plays in $fallbackLabel " +
        "until another is chosen."
}

// ---- The clip confession (I13b): a confession, not a tier -------------------------------------------------------

/** The clip sites in words, as `(label, count)` for the nonzero sites; the two packers are one voice, the lanes' sites summed. */
private fun SessionClipCounts.nonzeroSites(): List<Pair<String, Long>> = listOf(
    "digital volume" to dvcClamps,
    "headroom" to headroomClamps,
    "packer" to (packerClamps + hereticalPackerClamps),
    "source conversion" to hereticalSourceClamps,
).filter { it.second > 0L }

/**
 * The listener-facing confession, null when no clamp was met: "12 samples clamped (digital volume 9 · packer 3)".
 * Plain; the count is the session's. It moves no tier (it is not read by the fidelity aggregation).
 */
internal fun SessionClipCounts.confessionText(): String? {
    if (total <= 0L) return null
    val noun = if (total == 1L) "sample" else "samples"
    return "%,d $noun clamped (%s)".format(Locale.US, total, nonzeroSites().joinToString(" · ") { "${it.first} ${"%,d".format(Locale.US, it.second)}" })
}

/**
 * The resampler's lost-content confession, apart from the clamps: "3 input frames". Null when none was dropped. Plain.
 */
internal fun SessionClipCounts.droppedInputText(): String? {
    val lost = resamplerDroppedInputFrames
    if (lost <= 0L) return null
    return "%,d input %s".format(Locale.US, lost, if (lost == 1L) "frame" else "frames")
}
