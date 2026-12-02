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

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.common.benedictionShaping
import com.voxmachinaaudio.player.common.benedictionSynthesisCornerHz
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb
import com.voxmachinaaudio.player.persistence.TemperedPreferenceStore
import com.voxmachinaaudio.player.ui.util.formatThousands
import java.util.Locale

// The Benediction's words and per-tick derivations: pure functions over the displayed resolution, the live toggle and the loudness
// coverage. Nothing here is latched: every value is recomputed from the engine's per-tick state, so a seek, a track change or a
// release re-derives it. Voice is the user-facing role's (`ui_canonical_registry.md` §V): elevated, precise, teaching; no internal terms.

/**
 * The feature's public name: the DSP pill and the switch row read it. The Pipeline Card stage is its own capitals constant,
 * [BENEDICTION_CARD_STAGE], and the Codex (Entry XI) hard-codes "BassPrint" in its prose, so renaming the feature means changing this
 * constant, that one, and that paragraph.
 */
internal const val BENEDICTION_LABEL = "BassPrint"

/** The readout shown beside the notch while a DSD source rebuilds its regime ("applying"). */
internal const val BENEDICTION_APPLYING_TEXT = "Taking effect on this track…"

/** The line under the toggle's name: what powers the lift. */
internal const val BENEDICTION_TAGLINE = "Powered by the Engine's own QSS (Quadrature Sub-Octave Synthesis)"

/** The BassPrint mark's drawn size, shared by the DSP pill and the switch row so the tagline can align under the title. */
internal val BASSPRINT_MARK_ICON_SIZE: Dp = 18.dp

/** The Pipeline Card stage title (sibling grammar: capitals) and its one row's label. */
internal const val BENEDICTION_CARD_STAGE = "BASSPRINT"
internal const val BENEDICTION_CARD_ROW_LABEL = "Lift"

/**
 * Everything the heard-track line reads, assembled once per tick by the view model.
 *
 * @property enabled the toggle (the live setting, not the persisted one).
 * @property display the resolution shown for what is heard, with its stamped notch; null before any publication.
 * @property liveNotch the notch the engine is handed now: `enabled AND gate open ? notch : 0`.
 * @property sourceIsDsd the playing source is a DSD file (any regime).
 * @property policyRefuses the session's policy refuses the processor chain (Bit Perfect, the Modulated DSD creed).
 * @property heretical the heretical output path; its stage truth is [hereticalStage].
 * @property demotesAtRememberedNotch a native-DSD or DoP track is heard and would resolve to a running stage at the
 *   REMEMBERED notch (read with the toggle off too), so the stage would convert it to PCM.
 * @property heardTrackHasStaleRow the heard track HAS a loudness row, but the resolver reads it as not measured because
 *   its low-band scalars are absent (a re-measure is pending). Derived by the view model from the row's existence; the
 *   resolver is unchanged. Only read when the shown reason is [IdentityReason.NOT_MEASURED].
 * @property heardTrackNowMeasured the heard track's stored row is complete (present, low-band scalars held) though the displayed resolution still reads
 *   [IdentityReason.NOT_MEASURED]: a re-measure landed while the track plays, and the publisher keeps the earlier row for the SAME track (`TemperedPublisher.coldStart` and `publishAtJoin`), so the stage takes the new one only once another track has played.
 *   Derived by the view model from the row's own observed changes (`LoudnessMeasurementDao.observeBySongId`); the resolver and the publisher are unchanged. Only read for [IdentityReason.NOT_MEASURED], after
 *   the parked and stale cases. Two known limits: the heretical lane's behaviour is unchanged by this line, and a change of the PARKED flag alone (kept in the scan-failure table,
 *   which is not observed) does not re-trigger it; only a write to the track's loudness row does.
 * @property heardTrackLowBandParked the heard track has a loudness row lacking its low-band scalars AND is retry-parked: its
 *   re-measure will not come. Mutually exclusive with [heardTrackHasStaleRow]. Only read for [IdentityReason.NOT_MEASURED].
 * @property returnedDb the part of the stage's level cost that loudness normalization has returned to the listener, in dB
 *   (the credit as APPLIED, after the sink's limit; zero when none flows). The line states the
 *   level actually applied: the stage's modelled net level plus this.
 * @property sessionRegimeNotch the notch the session's DSD payload regime was decided at (`PlaybackEngine.sessionTemperedRegimeNotch`);
 *   null for a PCM payload. It differing from [liveNotch] is applying too, as in the first-snapshot compare.
 * @property gate the gate ([benedictionGateOf]); anything but [BenedictionGate.OPEN] is its own state,
 *   tested before the notch is read, so a gated BassPrint never reads "off".
 */
internal data class BenedictionReadoutInputs(
    val enabled: Boolean,
    val display: TemperedDisplay?,
    val liveNotch: Int,
    val sourceIsDsd: Boolean,
    val policyRefuses: Boolean,
    val heretical: Boolean,
    val demotesAtRememberedNotch: Boolean,
    val heardTrackHasStaleRow: Boolean = false,
    val heardTrackLowBandParked: Boolean = false,
    val heardTrackNowMeasured: Boolean = false,
    val returnedDb: Float = 0f,
    val hereticalStage: HereticalStageTruth? = null,
    val gate: BenedictionGate,
    val sessionRegimeNotch: Int? = null,
)

/**
 * The state of the gate: [OPEN] while Loudness Normalization is the source in force and
 * the path is not Penitent ([TemperedPreferenceStore.gateOpen]); [NOT_LOUDNESS] while another source is in force; [PENITENT] on the
 * Penitent path, which forces ReplayGain (a line of its own, and no link: no setting lifts the gate there).
 */
internal enum class BenedictionGate { OPEN, NOT_LOUDNESS, PENITENT }

/** The gate's state for the source in force and the path; its openness is [TemperedPreferenceStore.gateOpen], the ONE predicate. */
internal fun benedictionGateOf(source: NormalizationSource, penitent: Boolean): BenedictionGate = when {
    TemperedPreferenceStore.gateOpen(source, penitent) -> BenedictionGate.OPEN
    penitent -> BenedictionGate.PENITENT
    else -> BenedictionGate.NOT_LOUDNESS
}

/** The gated line, in the readout and above the section alike (one constant, I4; it quotes no notch). */
internal const val BENEDICTION_GATED_LINE =
    "BassPrint requires Loudness Normalization to be enabled, and reaches each track once it has been measured."

/** The Penitent path's line: no link, since no setting lifts the gate there. */
internal const val BENEDICTION_GATED_PENITENT_LINE = "BassPrint is withheld under the Penitent fidelity policy."

/** The line for a closed gate; null while it is open. */
internal fun benedictionGateLine(gate: BenedictionGate): String? = when (gate) {
    BenedictionGate.OPEN -> null
    BenedictionGate.NOT_LOUDNESS -> BENEDICTION_GATED_LINE
    BenedictionGate.PENITENT -> BENEDICTION_GATED_PENITENT_LINE
}

/**
 * The heretical session's stage truth, as the readout reads it: from the session's own diagnostics snapshot, never
 * from the USB publisher, so the line states the stage the listener's chain holds and the level its own gain applied.
 *
 * @property active the stage is live in the session's chain.
 * @property liftDb the live stage's lift, dB (null while no stage is live); [netLevelDb], [reachesTarget] and [upperLiftDb] (the fourth term's lift at the top of the band, 0 where withheld) likewise.
 * @property synthesisCornerHz the corner tier 2's synthesis runs at, null where it does not run ([com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot.temperedSynthesisCornerHz]).
 * @property shaping tier 3's onset shaping runs ([com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot.temperedShaping]).
 * @property returnedDb the part of the level cost loudness normalization returned (from the call that formed the applied gain).
 * @property dryReason why the session plays without the stage though the slider is above 0 ([com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot.temperedDryReason]).
 * @property builtNotch the notch the session was built at: the stale-rail compare for the applying signal.
 */
internal data class HereticalStageTruth(
    val active: Boolean,
    val liftDb: Double?,
    val netLevelDb: Double?,
    val returnedDb: Float,
    val reachesTarget: Boolean,
    val upperLiftDb: Double?,
    val dryReason: String?,
    val builtNotch: Int,
    val synthesisCornerHz: Double? = null,
    val shaping: Boolean = false,
)

/**
 * The derived readout: [heardLine] is one line, the stage's sentence (or two, where the lifted line names what Loudness Normalization returned) and, where one
 * applies, one trailing clause after it (the lift's limit, the policy's next-track note or the DSD demotion), so it can run to three sentences; [applying] shows beside it.
 */
internal data class BenedictionReadout(val heardLine: String, val applying: Boolean) {
    companion object {
        /** Before the engine is bound, or with nothing derived yet. */
        val EMPTY = BenedictionReadout(heardLine = "", applying = false)
    }
}

/**
 * Derive the readout. The heard-track line names, for the track now playing, what was done and its level cost, or why
 * nothing was; the applying signal is the stale-rail compare of the live notch against the notch stamped on the shown
 * resolution or the notch the session's regime was decided at, masked to a DSD file on a path that has a stage. A DSD
 * transport rebuilds its regime on a release, a PCM file modulated to DSD included, but the mask
 * shows applying for a DSD file only; the 100 ms rewind of a PCM session shows nothing.
 */
internal fun deriveBenedictionReadout(i: BenedictionReadoutInputs): BenedictionReadout {
    val display = i.display
    // A session assembled under a policy that permits the stage keeps it until the next track when the policy
    // is switched live to one that refuses it (the session's policy governs). The line then states the stage that runs, and what the new policy does to the next
    // track, never "withheld", which would read falsely while the stage plays.
    val stageKeptUnderNewPolicy = i.policyRefuses && !i.heretical && display?.resolution is TemperedResolution.Tempered
    val core = when {
        stageKeptUnderNewPolicy ->
            "${temperedLine(display!!.resolution as TemperedResolution.Tempered, i.returnedDb)} $CLAUSE_POLICY_NEXT_TRACK"
        i.policyRefuses -> LINE_POLICY_REFUSES
        // The gate is tested BEFORE the notch is read (`liveNotch == 0` is LINE_OFF, here and in the heretical line) and before the
        // no-display branch, so a gated BassPrint never reads "off". Under a policy that refuses the chain the policy's own line stands first (the creed withholds
        // regardless of the gate).
        i.gate != BenedictionGate.OPEN -> benedictionGateLine(i.gate)!!
        i.heretical -> hereticalLine(i)
        display == null -> if (i.enabled) LINE_NO_TRACK else LINE_OFF
        else -> when (val resolution = display.resolution) {
            is TemperedResolution.Tempered -> temperedLine(resolution, i.returnedDb)
            is TemperedResolution.Identity ->
                if (resolution.reason == IdentityReason.NOT_MEASURED && i.heardTrackLowBandParked) LINE_LOW_BAND_PARKED
                else if (resolution.reason == IdentityReason.NOT_MEASURED && i.heardTrackHasStaleRow) LINE_AWAITING_REMEASURE
                else if (resolution.reason == IdentityReason.NOT_MEASURED && i.heardTrackNowMeasured) LINE_MEASURED_TAKES_EFFECT_AFTER_ANOTHER_TRACK
                else identityLine(resolution.reason)
        }
    }
    val isFixedDsd = (display?.resolution as? TemperedResolution.Identity)?.reason == IdentityReason.FIXED_DSD_REGIME
    // A closed gate claims no DSD conversion: nothing converts while BassPrint is withheld.
    val line = if (i.demotesAtRememberedNotch && !i.policyRefuses && !i.heretical && !isFixedDsd && i.gate == BenedictionGate.OPEN) {
        "$core $CLAUSE_DSD_DEMOTION"
    } else {
        core
    }
    // The applying signal: on the USB lane, a DSD transport rebuilds its regime on a release (a PCM file modulated to DSD too), but applying is masked to a DSD file
    // ([BenedictionReadoutInputs.sourceIsDsd]; the 100 ms rewind of a PCM session shows nothing); on the heretical
    // lane every release is a settled rebuild at the position ("rebuilding at position"), so a session built at another notch than the live one is applying.
    // A session whose dry reason is NO_LIBRARY_TRACK does not depend on the notch and is never rebuilt for it, so it is never "applying".
    val hereticalApplying = i.heretical && !i.policyRefuses &&
        i.hereticalStage?.let { it.builtNotch != i.liveNotch && it.dryReason != "NO_LIBRARY_TRACK" } == true
    val applying = hereticalApplying ||
        (display != null && i.sourceIsDsd && !i.policyRefuses && !i.heretical &&
            (display.notch != i.liveNotch || (i.sessionRegimeNotch != null && i.sessionRegimeNotch != i.liveNotch)))
    return BenedictionReadout(heardLine = line, applying = applying)
}

/**
 * The heretical lane's heard-track line: the stage's truth from the session's own snapshot. The lifted case states
 * what the chain holds and what its gain applied; a session that plays dry says why, in the words the USB lane's identity reasons already carry where the reason
 * is the same, and its own where it is the lane's (no library row, a row not read in time).
 */
private fun hereticalLine(i: BenedictionReadoutInputs): String {
    val stage = i.hereticalStage
    return when {
        i.liveNotch == 0 -> LINE_OFF
        stage == null -> LINE_NO_TRACK
        stage.active && stage.liftDb != null && stage.netLevelDb != null ->
            liftedLine(stage.liftDb, stage.netLevelDb, stage.returnedDb, stage.reachesTarget, stage.upperLiftDb, stage.synthesisCornerHz, stage.shaping)
        stage.dryReason == null -> LINE_HERETICAL_SETTLING
        else -> when (stage.dryReason) {
            "NO_LIBRARY_TRACK" -> "BassPrint reaches only the tracks of your library, and leaves this one unaltered."
            "ROW_NOT_READ" -> "This track's measurement could not be read in time; BassPrint leaves it unaltered until the next track or seek."
            "BUILD_FAILED" -> identityLine(IdentityReason.STAGE_UNAVAILABLE)
            else -> runCatching { IdentityReason.valueOf(stage.dryReason) }.getOrNull()
                ?.let { identityLine(it) } ?: LINE_HERETICAL_UNALTERED
        }
    }
}

/**
 * The lifted case: the lift and the level actually applied; the limit stated where the shelf bound was hit. The level is the
 * stage's modelled net level plus [returnedDb], the part loudness normalization gave back: with
 * nothing returned it is the stage's own cost; with the whole cost returned the line says the loudness is unchanged;
 * with a part returned it names the level that remains and what was returned.
 */
private fun temperedLine(t: TemperedResolution.Tempered, returnedDb: Float): String =
    liftedLine(
        t.liftDb, t.netLevelDb, returnedDb, t.reachesTarget, temperedUpperLiftDb(t.upperGain),
        benedictionSynthesisCornerHz(t.sigma, t.synthesisCornerHz), benedictionShaping(t.shapingGain),
    )

/**
 * The lifted line from its figures: the ONE wording both lanes share (the heretical lane reads them off its session's snapshot). [upperLiftDb] is the
 * fourth term's lift at the top of the band: when it prints above 0.0 the line names it beside the bass lift. [synthesisCornerHz]
 * (null where tier 2 does not run) and [shaping] (tier 3 runs) are named: where either runs the line is composed clause by clause and
 * its loudness ends in a sentence of its own; where neither runs the line is the bass-only or the bass-and-highs line, byte for byte as before.
 */
private fun liftedLine(
    liftDb: Double,
    netLevelDb: Double,
    returnedDb: Float,
    reachesTarget: Boolean,
    upperLiftDb: Double?,
    synthesisCornerHz: Double?,
    shaping: Boolean,
): String {
    val lift = String.format(Locale.ROOT, "%+.1f", liftDb)
    if (synthesisCornerHz != null || shaping) {
        val highs = if (upperTermShown(upperLiftDb)) "up to ${String.format(Locale.ROOT, "%+.1f", upperLiftDb)} dB against the midrange" else null
        val head = if (synthesisCornerHz != null) {
            val synthesis = "Low bass raised $lift dB, and sub-bass the recording does not hold synthesized below ${String.format(Locale.ROOT, "%.0f", synthesisCornerHz)} Hz."
            when {
                shaping && highs != null -> "$synthesis The onset of each stroke of bass is shaped, and the highs raised $highs."
                shaping -> "$synthesis The onset of each stroke of bass is shaped."
                highs != null -> "$synthesis The highs are raised $highs."
                else -> synthesis
            }
        } else {
            "Low bass raised $lift dB, and the onset of each stroke of bass shaped${if (highs != null) "; highs $highs" else ""}."
        }
        val loudness = when {
            returnedDb < RETURNED_LEVEL_FLOOR_DB -> "Loudness ${String.format(Locale.ROOT, "%+.1f", netLevelDb)} dB."
            kotlin.math.abs(netLevelDb + returnedDb) < RETURNED_LEVEL_FLOOR_DB ->
                "Loudness Normalization returns the level this costs, so loudness is unchanged."
            else -> "Loudness ${String.format(Locale.ROOT, "%+.1f", netLevelDb + returnedDb)} dB after Loudness Normalization returned ${String.format(Locale.ROOT, "%.1f", returnedDb)} dB."
        }
        val composed = "$head $loudness"
        return if (reachesTarget) composed else "$composed The lift has reached its limit, short of the level you chose."
    }
    // With the term the lift is named against the midrange (the highs and the bass stand raised against it); the clause ends in a semicolon where a loudness
    // figure follows and a full stop where the returned-level sentence follows. Without it the three bass-only strings stand byte for byte.
    val raised = if (upperTermShown(upperLiftDb)) {
        "Low bass raised $lift dB and highs up to ${String.format(Locale.ROOT, "%+.1f", upperLiftDb)} dB, against the midrange"
    } else {
        "Low bass raised $lift dB"
    }
    val figureJoin = if (upperTermShown(upperLiftDb)) ";" else ","
    val base = when {
        returnedDb < RETURNED_LEVEL_FLOOR_DB ->
            "$raised$figureJoin loudness ${String.format(Locale.ROOT, "%+.1f", netLevelDb)} dB."
        kotlin.math.abs(netLevelDb + returnedDb) < RETURNED_LEVEL_FLOOR_DB ->
            "$raised. Loudness Normalization returns the level this costs, so loudness is unchanged."
        else -> {
            val applied = String.format(Locale.ROOT, "%+.1f", netLevelDb + returnedDb)
            val returned = String.format(Locale.ROOT, "%.1f", returnedDb)
            "$raised$figureJoin loudness $applied dB after Loudness Normalization returned $returned dB."
        }
    }
    return if (reachesTarget) base else "$base The lift has reached its limit, short of the level you chose."
}

/** The upper term is stated only when its figure would print above 0.0 dB (a withheld term, or one under half a tenth, leaves today's strings byte for byte). */
private fun upperTermShown(upperLiftDb: Double?): Boolean =
    upperLiftDb != null && upperLiftDb.isFinite() && upperLiftDb >= RETURNED_LEVEL_FLOOR_DB

/** Below this the returned level is not stated (it would print as 0.0 dB). */
private const val RETURNED_LEVEL_FLOOR_DB = 0.05

/** Every reason a track plays untouched, named; an exhaustive `when` with no `else`, so a new reason cannot go unworded. */
private fun identityLine(reason: IdentityReason): String = when (reason) {
    // Names the policy the playback was BUILT under: the stamp governs this session, and the live policy may since have changed.
    IdentityReason.POLICY_REFUSES -> LINE_POLICY_REFUSED_AT_BUILD
    IdentityReason.SLIDER_AT_ZERO -> LINE_OFF
    IdentityReason.NO_TIER_ENABLED -> "BassPrint has nothing to apply here, and leaves this track unaltered."
    IdentityReason.NOT_MEASURED -> "This track has not yet been measured; BassPrint leaves it unaltered."
    IdentityReason.NO_LOW_BAND -> "This track holds no low bass to lift; BassPrint leaves it unaltered."
    IdentityReason.AT_OR_ABOVE_TARGET ->
        "This track already carries the bass this level asks for, or more; BassPrint leaves it unaltered."
    IdentityReason.FIXED_DSD_REGIME ->
        "This is native DSD, which BassPrint does not alter; a change takes effect when the track next begins."
    IdentityReason.STAGE_UNAVAILABLE ->
        "BassPrint could not begin for this playback, and leaves this track unaltered."
}

private const val LINE_OFF = "BassPrint is off, and leaves this track unaltered."
private const val LINE_NO_TRACK = "BassPrint takes effect when a track begins to play."
private const val LINE_POLICY_REFUSES = "Withheld under the present fidelity policy, which permits no alteration of the signal."
private const val LINE_POLICY_REFUSED_AT_BUILD =
    "Withheld under the fidelity policy this playback began with, which permits no alteration of the signal."
private const val CLAUSE_POLICY_NEXT_TRACK = "The fidelity policy now in force withholds BassPrint from the next track."
private const val LINE_HERETICAL_SETTLING = "BassPrint takes effect as this track settles."
private const val LINE_HERETICAL_UNALTERED = "BassPrint leaves this track unaltered."
private const val LINE_AWAITING_REMEASURE =
    "This track's measurement is out of date and awaits renewal; BassPrint leaves it unaltered."

/**
 * The playing track's row was renewed under it: measured now, but the stage takes it up only once another track has played. The publisher keeps its held row
 * for the SAME track (`TemperedPublisher.coldStart` and `publishAtJoin`), so even a restart of this track plays as before; a different track's play releases it.
 */
private const val LINE_MEASURED_TAKES_EFFECT_AFTER_ANOTHER_TRACK =
    "This track has now been measured; BassPrint takes effect on it once another track has played."
private const val LINE_LOW_BAND_PARKED =
    "This track's low bass could not be measured; BassPrint leaves it unaltered."
private const val CLAUSE_DSD_DEMOTION = "Engaging BassPrint converts native DSD to PCM."

/**
 * The Pipeline Card's one row: the lift, what the stage adds beyond it, and the loudness actually applied (the stage's net level plus [returnedDb], what
 * loudness normalization returned); null when the displayed resolution is not a running stage.
 */
internal fun benedictionCardRowText(display: TemperedDisplay?, returnedDb: Float = 0f): String? {
    val t = display?.resolution as? TemperedResolution.Tempered ?: return null
    return benedictionCardRowTextOf(
        t.liftDb, t.netLevelDb, returnedDb, temperedUpperLiftDb(t.upperGain),
        benedictionSynthesisCornerHz(t.sigma, t.synthesisCornerHz), benedictionShaping(t.shapingGain),
    )
}

/**
 * The Pipeline Card's one row from its figures, the ONE wording both lanes share: the engine card reads them off
 * the displayed resolution, the heretical card off its session's snapshot. Each segment is named only where it runs, in order: the bass lift, tier 2's synthesis at
 * [synthesisCornerHz] (null where it does not run), tier 3's onset shaping ([shaping]), the upper band's lift [upperLiftDb], the loudness.
 * Null when the lift or the net level is absent (no stage is live).
 */
internal fun benedictionCardRowTextOf(
    liftDb: Double?,
    netLevelDb: Double?,
    returnedDb: Float,
    upperLiftDb: Double?,
    synthesisCornerHz: Double? = null,
    shaping: Boolean = false,
): String? {
    if (liftDb == null || netLevelDb == null) return null
    val extras = listOfNotNull(
        synthesisCornerHz?.let { "sub-bass synthesized below ${String.format(Locale.ROOT, "%.0f", it)} Hz" },
        "onsets shaped".takeIf { shaping },
        if (upperTermShown(upperLiftDb)) "highs ${String.format(Locale.ROOT, "%+.1f", upperLiftDb)} dB against the midrange" else null,
    )
    // With any further segment the bass figure is labelled ("bass +9.9 dB · onsets shaped · loudness ..."); alone the row is today's string.
    val bass = "${if (extras.isEmpty()) "" else "bass "}${String.format(Locale.ROOT, "%+.1f", liftDb)} dB"
    val loudness = "loudness ${String.format(Locale.ROOT, "%+.1f", netLevelDb + returnedDb)} dB"
    return (listOf(bass) + extras + loudness).joinToString(" · ")
}

/**
 * Whether the stage's level cost can be returned at all: the loudness source is the live one
 * and a sink carries it (the digital sink only while the structural volume gate is on; the hardware sink only with a usable volume
 * control, [hvcUsable]: an HVC present with a range). Derived from the live selectors, never latched.
 */
internal fun benedictionGiveBackCanFlow(
    source: com.voxmachinaaudio.player.engine.gain.NormalizationSource,
    sink: com.voxmachinaaudio.player.engine.gain.RgSink,
    dvcEffective: Boolean,
    hvcUsable: Boolean,
    heretical: Boolean = false,
    penitent: Boolean = false,
): Boolean = if (heretical) {
    // On the heretical lane the give-back flows when Loudness Normalization is the live source and the policy is not
    // Penitent (which forces ReplayGain: its credit is 0, structurally). The sink and DVC terms do not apply: the lane applies the level in the float domain, and the
    // phone's volume is the phone's.
    source == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS && !penitent
} else source == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS &&
    sink != com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED &&
    (sink != com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL || dvcEffective) &&
    (sink != com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE || hvcUsable)

/** The passive note stands while BassPrint is on and the give-back cannot flow; never a prompt. */
internal fun benedictionShowsGiveBackNote(on: Boolean, canFlow: Boolean): Boolean = on && !canFlow

/**
 * The passive note beneath the slider and its tap-through to the normalization setting; it stands for the leftover case only: the gate is open,
 * BassPrint runs, and no output can carry the level. The link is also the gated line's way out.
 */
internal const val BENEDICTION_GIVE_BACK_NOTE =
    "The level BassPrint takes from a track is not being returned, because the present output cannot carry it."
internal const val BENEDICTION_GIVE_BACK_NOTE_LINK = "Open normalization settings"

/**
 * The tab's readiness line, "N of M tracks are prepared": [LoudnessCoverageWitness.Snapshot.lowBandReadyTracks] of
 * [LoudnessCoverageWitness.Snapshot.benedictionDenominator], the measurable denominator less the low-band-parked tracks (a count,
 * never a bare percentage that could pass for progress). When any are parked, a trailing sentence names them. "No track has
 * yet been measured" when measurement has never been enabled ([consentAcknowledged] false).
 */
internal fun benedictionReadyLine(snapshot: LoudnessCoverageWitness.Snapshot?, consentAcknowledged: Boolean): String? = when {
    !consentAcknowledged -> "No track has yet been measured."
    snapshot == null -> null
    else -> {
        val prepared = "${formatThousands(snapshot.lowBandReadyTracks.toLong())} of ${formatThousands(snapshot.benedictionDenominator)} tracks are prepared for BassPrint."
        val parked = snapshot.lowBandParkedTracks
        when {
            parked <= 0 -> prepared
            parked == 1 -> "$prepared 1 track's low bass could not be measured; BassPrint leaves it unaltered."
            else -> "$prepared ${formatThousands(parked.toLong())} tracks' low bass could not be measured; BassPrint leaves them unaltered."
        }
    }
}

/** The soft gate's line, shown while loudness measurement is paused or has never been enabled. */
internal const val BENEDICTION_SOFT_GATE_TEXT =
    "Loudness Measurement is not in operation, so BassPrint reaches only the tracks already measured."

/**
 * The purpose line above the slider: two paragraphs, joined by one blank line. The headroom cost and the midrange stay stated in Codex Entry XVIII and in the heard line.
 */
internal const val BENEDICTION_PURPOSE =
    "BassPrint, through the mysteries of the Quadrature, alters each measured track according to its own sonic signature, " +
        "in two ways: first, it seamlessly raises, synthesizes, and shapes the sacred bass and sub-bass frequencies, " +
        "and second, proportionally lifts the highs to preserve clarity and detail. " +
        "It likewise labors in tandem with Loudness Normalization in order to preserve the same volume across tracks." +
        "\n\n" +
        "BassPrint only ever elevates to a preset target level, which can be set below."

/**
 * One line shown beneath the readiness count when a waiting reason is shown: it names the
 * existing High-Speed Measurement setting in Loudness Measurement.
 */
internal const val BENEDICTION_HIGH_SPEED_HINT =
    "The High-Speed Measurement setting, found in Loudness Measurement, permits measuring without waiting for the charger."

/** The hint is owed only to the two reasons it can cure: waiting for the charger, and the battery pauses. */
internal fun benedictionShowsHighSpeedHint(
    status: com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus?,
): Boolean = when (status) {
    com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus.WAITING_FOR_CHARGER,
    com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY,
    -> true
    else -> false
}

/** The soft gate's link text, to the Loudness Measurement page. */
internal const val BENEDICTION_SOFT_GATE_LINK = "Open Loudness Measurement"

/**
 * The heretical session's stage truth from a merged diagnostics frame: the snapshot's own fields, null for a frame that is
 * not the heretical lane's. The ONE mapping the readout reads, so the line, the Pipeline Card row and the export all state what the session's chain holds.
 */
internal fun hereticalStageTruthOf(diag: com.voxmachinaaudio.player.common.PipelineDiagnostics?): HereticalStageTruth? {
    val snap = (diag as? com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics)?.snapshot ?: return null
    return HereticalStageTruth(
        active = snap.temperedActive,
        liftDb = snap.temperedLiftDb,
        netLevelDb = snap.temperedNetLevelDb,
        returnedDb = snap.temperedReturnedDb,
        reachesTarget = snap.temperedReachesTarget,
        upperLiftDb = snap.temperedUpperLiftDb,
        synthesisCornerHz = snap.temperedSynthesisCornerHz,
        shaping = snap.temperedShaping,
        dryReason = snap.temperedDryReason,
        builtNotch = snap.temperedBuiltNotch,
    )
}

