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

import com.voxmachinaaudio.player.audio.diagnostics.ModulatorAdmissionDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorWatchDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import java.util.Locale
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher

/**
 * Render-seam derivation of the Signal Path card's MODULATION stage. Pure mapping from
 * [RenderTruth.ModulatedDsdRender] to the stage's row text, extracted from `RenderPipelineCard`
 * so the real function the composable calls is testable in plain unit scope (mirrors
 * [TranscodeRowDerivation] and [EnvelopeRenderDerivation]). It also serves a second reader, the
 * Advanced Diagnostics DSD MODULATION section: the same
 * render-derived rows under short labels, plus the rate, watch, loop-event and admission rows
 * mapped from the published facts. The section and all five of its groups always show, so every
 * row function returns its full label set whether or not its fact was published.
 *
 * The render-derived rows ([derive], [formatLine], [unitRows]) come from the render truth, which
 * was filled from the modulating unit's own description: the loop order, the oversampling chain,
 * the headroom and the delay posture are never constants at this seam. The section rows
 * ([rateRows], [watchRows], [loopEventRows], [admissionRows]) come from the published
 * `modulatedStoredRate` / `modulatedRateCap`, `modulatorWatch` and `modulatorAdmission` and
 * nothing else (`diag.P4`: absence, never a stand-in; the `ModulatorDiagnostics.kt` KDoc says what
 * each watch and admission figure is). The unit rows come from the render and read "—" when there
 * is none. A figure that was not published is "—" (or, for the rate rows, their stated "unset" /
 * "none"), never a stand-in number.
 *
 * The headroom row is a statement of the unit's intrinsic modulation reference, never a loss:
 * the unit modulates to the SACD 50 % reference, so full-scale PCM is reproduced 6.02 dB below the
 * 1-bit stream's own full scale. No row text describes the headroom as a loss, and the tests
 * check the row strings for it. (Prose elsewhere in this file may use the word of a lossy
 * source codec.)
 */
object ModulationStageDerivation {

    /** The MODULATION stage's four rows, in card order. */
    data class ModulationRows(
        /** e.g. "DSD256 - 7th order". */
        val target: String,
        /** e.g. "147/80 -> x64" or "x64" (glyphs, not ASCII). */
        val oversample: String,
        /** e.g. "-6.02 dB - intrinsic - SACD 50 % modulation reference". */
        val headroom: String,
        /** "trimmed" when the unit discarded its leading delay, else "not trimmed". */
        val delay: String,
    )

    /** Derives the four rows for [render]. */
    fun derive(render: RenderTruth.ModulatedDsdRender): ModulationRows {
        val rateName = DsdRate.fromBitRateHz(render.wire.dsdRateHz)?.displayName ?: "${render.wire.dsdRateHz} Hz"
        return ModulationRows(
            target = "$rateName · ${ordinal(render.loopOrder)} order",
            oversample = render.oversampleStage.replace("->", "→").replace("x", "×"),
            headroom = "${signedDb(render.headroomDb)} · intrinsic — SACD 50 % modulation reference",
            delay = if (render.leadingDelayTrimmed) "trimmed" else "not trimmed",
        )
    }

    /** One labelled line of the Advanced Diagnostics DSD MODULATION section. */
    data class SectionRow(val label: String, val value: String)

    /** An ordered run of [SectionRow]s, under [heading] when it has one (a sub-heading above the rows). */
    data class SectionGroup(val heading: String?, val rows: List<SectionRow>)

    /**
     * The ADMISSION group's sub-heading. The group is a retained record that outlives the session, so it
     * is named the last launch's, never left to read as a live figure. The heading over "—" rows means
     * no modulated launch has reached its admission check in this Engine instance (the publisher
     * lives as long as `PlaybackEngine`); `resetSession` keeps the record.
     *
     * This is the one statement of that meaning; the other KDocs point here.
     */
    const val ADMISSION_HEADING = "Last Modulated Launch"

    /** The figure's absence on a row: nothing was published, or the publisher recorded no figure. Never a stand-in number. */
    private const val NO_FIGURE = "—"

    /**
     * The section's UNIT group (render lifetime): the four rows of [derive], labelled for the
     * diagnostics screen. The text is [derive]'s, unchanged. Every row reads "—" while [render] is
     * null, the unit stated as absent and never as a stand-in; the screen's selector says when it
     * passes none (`modulationSectionGroupsFor`).
     */
    fun unitRows(render: RenderTruth.ModulatedDsdRender?): List<SectionRow> {
        if (render == null) {
            return listOf(
                SectionRow("Modulation", NO_FIGURE),
                SectionRow("Oversample", NO_FIGURE),
                SectionRow("Mod Headroom", NO_FIGURE),
                SectionRow("Mod Delay", NO_FIGURE),
            )
        }
        val rows = derive(render)
        return listOf(
            SectionRow("Modulation", rows.target),
            SectionRow("Oversample", rows.oversample),
            SectionRow("Mod Headroom", rows.headroom),
            SectionRow("Mod Delay", rows.delay),
        )
    }

    /**
     * The RATE group (engine lifetime), from the two published rate facts: the listener's stored rate
     * ("unset" while the store holds none) and the Engine-held cap ("none" while none is set). Neither
     * is an effective rate; the rate in force is the UNIT group's Modulation row.
     */
    fun rateRows(stored: DsdRate?, cap: DsdRate?): List<SectionRow> = listOf(
        SectionRow("Stored Rate", stored?.displayName ?: "unset"),
        SectionRow("Rate Cap", cap?.displayName ?: "none"),
    )

    /**
     * The WATCH group (session lifetime), from the watch's last published reading. Every row reads
     * "—" while [watch] is null: nothing to show, either not yet published or withheld by the
     * screen's selector without a modulated render (`modulationSectionGroupsFor`). A fraction that
     * the watch left null (no span to measure) is "—" too.
     */
    fun watchRows(watch: ModulatorWatchDiagnostics?): List<SectionRow> = listOf(
        SectionRow("Watch Verdict", watch?.verdict ?: NO_FIGURE),
        SectionRow("Watch Gated", watch?.let { yesNo(it.gated) } ?: NO_FIGURE),
        SectionRow("Mod Busy", watch?.busyFraction?.let(::fraction) ?: NO_FIGURE),
        SectionRow("Decoder Share", watch?.decoderShare?.let(::fraction) ?: NO_FIGURE),
        SectionRow("Watch Window", watch?.let { "${it.samples} ${if (it.samples == 1) "sample" else "samples"} / ${it.spanMs} ms" } ?: NO_FIGURE),
    )

    /**
     * The LOOP-EVENT group: the session-cumulative totals the watch publishes (every reader the session
     * has had, summed). "—" while [watch] is null: nothing to show, either not yet published or
     * withheld by the screen's selector without a modulated render (`modulationSectionGroupsFor`).
     */
    fun loopEventRows(watch: ModulatorWatchDiagnostics?): List<SectionRow> = listOf(
        SectionRow("Overloads", watch?.overloads?.toString() ?: NO_FIGURE),
        SectionRow("Clips", watch?.clips?.toString() ?: NO_FIGURE),
        SectionRow("Non-Finite", watch?.nonFinite?.toString() ?: NO_FIGURE),
    )

    /**
     * The ADMISSION group: the record of the LAST modulated launch's first fill, which outlives the
     * session and is overwritten only by the next launch; the screen sets it under [ADMISSION_HEADING].
     * Every row reads "—" while [admission] is null (what that means is stated at
     * [ADMISSION_HEADING]). The fill time is "—" when the publisher recorded no figure
     * ([ModulatorAdmissionDiagnostics.fillElapsedMs] is -1 then; any negative reads as no figure).
     * The load is the load as published: the one the verdict used when it reached the load test,
     * and unused on an early exit; "—" when none was produced.
     */
    fun admissionRows(admission: ModulatorAdmissionDiagnostics?): List<SectionRow> {
        if (admission == null) {
            return listOf(
                SectionRow("Admission", NO_FIGURE),
                SectionRow("Fill Time", NO_FIGURE),
                SectionRow("Timed Out", NO_FIGURE),
                SectionRow("Mod Load", NO_FIGURE),
                SectionRow("Load Window", NO_FIGURE),
            )
        }
        return listOf(
            SectionRow("Admission", admission.verdict),
            SectionRow(
                "Fill Time",
                if (admission.fillElapsedMs < 0L) NO_FIGURE else "${admission.fillElapsedMs} ms",
            ),
            SectionRow("Timed Out", yesNo(admission.timedOut)),
            SectionRow("Mod Load", admission.modulatorLoad?.let(::fraction) ?: NO_FIGURE),
            SectionRow("Load Window", admission.loadWindow ?: NO_FIGURE),
        )
    }

    private fun yesNo(value: Boolean): String = if (value) "Yes" else "No"

    /** Three-decimal figure, the exporter's own precision, so a reader can set a screen beside an export. */
    private fun fraction(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

    /**
     * The Now Playing format line of a modulated render: the SOURCE as it is, an arrow, the DSD rate
     * it was modulated to - "FLAC 44.1 kHz / 16 \u2192 DSD256" (bit depth omitted for lossy sources,
     * which carry none: never fabricated). Grammar: source, an arrow, target - a
     * readout beside nothing it controls, so it states the transformation and claims no audibility.
     */
    fun formatLine(render: RenderTruth.ModulatedDsdRender): String {
        val rateName = DsdRate.fromBitRateHz(render.wire.dsdRateHz)?.displayName ?: "${render.wire.dsdRateHz} Hz"
        val hz = render.source.sampleRateHz
        val rate = SessionCreationDispatcher.sourceRateKhzLabel(hz)
        val depth = render.source.bitDepth?.let { " / $it" } ?: ""
        return "${render.source.codec} $rate$depth \u2192 $rateName"
    }

    /**
     * The phase-0 channel transforms the modulated family applies before the unit, named exactly as
     * the PCM float path names them, so the card's CHANNEL CONFORM stage reuses the one derivation
     * (`deriveSacredChannelConform`) instead of growing a second: mono is fanned out, more than two
     * channels are downmixed, stereo passes through untouched.
     */
    fun channelTransformsFor(sourceChannelCount: Int): List<TransformationRequirement> = when {
        sourceChannelCount == 1 -> listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
        sourceChannelCount > 2 -> listOf(TransformationRequirement.DOWNMIX_TO_STEREO)
        else -> emptyList()
    }

    /** "7th", "1st", "2nd", "3rd", "11th" - the English ordinal of a loop order. */
    internal fun ordinal(n: Int): String {
        val suffix = when {
            n % 100 in 11..13 -> "th"
            n % 10 == 1 -> "st"
            n % 10 == 2 -> "nd"
            n % 10 == 3 -> "rd"
            else -> "th"
        }
        return "$n$suffix"
    }

    /** Two-decimal dB with a true minus sign (U+2212) for negatives, e.g. "−6.02 dB". */
    internal fun signedDb(db: Double): String {
        val text = String.format(Locale.ROOT, "%.2f", db)
        return (if (text.startsWith("-")) "−" + text.substring(1) else text) + " dB"
    }
}
