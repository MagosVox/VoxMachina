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

package com.voxmachinaaudio.player.ui.screens.dsp

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.persistence.TemperedPreferenceStore
import com.voxmachinaaudio.player.ui.components.COGITATING_SIGIL_INLINE_SLOT_SIZE
import com.voxmachinaaudio.player.ui.components.CogitatingSigil
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.rememberAlterationForbiddenText
import com.voxmachinaaudio.player.ui.screens.settings.PassageSliderRow
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.BASSPRINT_MARK_ICON_SIZE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_APPLYING_TEXT
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_GIVE_BACK_NOTE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_GIVE_BACK_NOTE_LINK
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_HIGH_SPEED_HINT
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_LABEL
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_PURPOSE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_SOFT_GATE_LINK
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_TAGLINE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_SOFT_GATE_TEXT
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionGate
import com.voxmachinaaudio.player.ui.viewmodel.BenedictionReadout
import com.voxmachinaaudio.player.ui.viewmodel.benedictionGateLine
import com.voxmachinaaudio.player.ui.viewmodel.benedictionReadyLine
import com.voxmachinaaudio.player.ui.viewmodel.benedictionShowsGiveBackNote
import com.voxmachinaaudio.player.ui.viewmodel.benedictionShowsHighSpeedHint

/**
 * The Benediction sub-section (Basshead's Benediction): one toggle, a slider of levels 1 … 10,
 * the heard-track line, and the measurement coverage. Parity with [CrossfeedSubSection]'s grammar: a dark scrolling
 * column, an enable row with the Bit Perfect lockout, and the same adoption gate.
 *
 * - **The toggle owns off.** Off is dimmed and inert, with the slider visible at its remembered notch. Under Bit Perfect
 *   the switch is forced off and a tap shows the "Alteration Forbidden" dialog, a parity copy of Crossfeed's (a
 *   consolidated dialog is a docketed side sweep, not this surface's work).
 * - **No Apply Now button.** A slider release and a toggle flip apply themselves (the view model's
 *   `applyTemperedNow`); the "applying" signal beside the line is the only feedback, and it shows only while a DSD source
 *   rebuilds its regime.
 * - **One line for the track now playing**, derived per tick by the view model ([readout]), with the level cost.
 * - **Coverage never dims the slider.** The cog shows only while the Backfill work is RUNNING; otherwise the tab shows
 *   "N of M ready" and the governor's reason, in an area that keeps the sigil's slot height whether or not the cog
 *   shows. While measurement is not running, a plain line says the lift reaches only tracks already measured, and
 *   links to Loudness Measurement ([onOpenLoudnessManagement]).
 *
 * - **The gate.** BassPrint takes effect only while Loudness Normalization is the source in
 *   force and the path is not Penitent. While [gate] is closed the switch shows OFF whatever is stored, the section is greyed and not interactive
 *   (the ReplayGain gate's manner, `ReplayGainSection`: the title, the mark and the tagline take a colour-level alpha, [GATED_SECTION_ALPHA]; the switch keeps only
 *   `enabled = false` and its own colours; the purpose line renders as it does with BassPrint off), and one reason line says why: with the link [onOpenNormalizationSettings] ("Open
 *   normalization settings") when another source is in force, and without any on the Penitent path (no setting lifts it there). The stored toggle
 *   and level are never changed by the gate (I2), and a tap on the gated section changes no setting and opens no dialog (I6). The give-back's
 *   passive note stands for the leftover case only: the gate is open, BassPrint runs, and no output can carry the level ([giveBackCanFlow]).
 *   Under a policy that refuses the chain the lockout above stands instead (the creed withholds regardless of the gate).
 *
 * Words are the surface's own (`BenedictionReadout.kt`), under one label constant, [BENEDICTION_LABEL].
 */
@Composable
internal fun BenedictionSubSection(
    enabled: Boolean,
    notch: Int,
    isBitPerfect: Boolean,
    readout: BenedictionReadout,
    coverage: LoudnessCoverageWitness.Snapshot?,
    consentAcknowledged: Boolean,
    measurementEnabled: Boolean,
    acquisitionStatus: LoudnessAcquisitionStatus?,
    backfillRunning: Boolean,
    onSetEnabled: (Boolean) -> Unit,
    onSetNotch: (Int) -> Unit,
    onOpenLoudnessManagement: () -> Unit,
    /** The loudness source is live and a sink carries it, so BassPrint's level cost can be returned (L5's note). */
    giveBackCanFlow: Boolean,
    /** The note's and the gated line's tap-through to the normalization setting (the gate's way out). */
    onOpenNormalizationSettings: () -> Unit,
    /** The gate's state ([BenedictionGate]); closed while Loudness Normalization is not the source in force, or on the Penitent path. */
    gate: BenedictionGate,
    /**
     * False during session adoption — gates the toggle and the slider (as in [CrossfeedSubSection]). Separate from
     * [isBitPerfect], which has its own lockout. I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val voxDims = LocalVoxDimensions.current

    // Parity copy of CrossfeedSubSection's "Alteration Forbidden" popup: under a policy that refuses the processor chain
    // the switch is forced off and a tap shows this.
    var showTogglePopup by remember { mutableStateOf(false) }
    if (showTogglePopup) {
        AlertDialog(
            onDismissRequest = { showTogglePopup = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Alteration Forbidden") },
            text = {
                val flavorText = rememberAlterationForbiddenText()
                Text(
                    flavorText,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = { showTogglePopup = false }) {
                    Text("OK", color = WarmWhiteAccent)
                }
            },
        )
    }

    // Under a policy that refuses the chain the lockout stands (forced off, "Alteration Forbidden"); otherwise a closed gate shows the
    // switch OFF whatever is stored, greys the section and makes it inert, the stored toggle and level untouched (ReplayGainSection's manner).
    val gated = gate != BenedictionGate.OPEN && !isBitPerfect
    val on = enabled && !isBitPerfect && !gated
    val greyAlpha = if (gated) GATED_SECTION_ALPHA else 1f
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = voxDims.horizontalPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // ---- Toggle row (the lockout as Crossfeed's) ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                // The BassPrint mark (cog ring with three bars) stands beside the name: ic_bassprint_mark.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(R.drawable.ic_bassprint_mark),
                        contentDescription = null,
                        tint = (if (on) WarmWhiteAccent else DimWhite).copy(alpha = greyAlpha),
                        modifier = Modifier.size(BASSPRINT_MARK_ICON_SIZE),
                    )
                    Spacer(modifier = Modifier.width(voxDims.spacerXs))
                    Text(
                        "Enable $BENEDICTION_LABEL",
                        style = MaterialTheme.typography.bodyMedium,
                        color = (if (on) WarmWhiteAccent else if (gated) DimWhite else LocalTextContrastColors.current.lead).let { it.copy(alpha = it.alpha * greyAlpha) },
                    )
                }
                Text(
                    BENEDICTION_TAGLINE,
                    style = MaterialTheme.typography.labelSmall,
                    // Gated: DimWhite at the section's grey alpha. Otherwise the lead tier, its own alpha kept.
                    color = (if (gated) DimWhite else LocalTextContrastColors.current.lead).let { it.copy(alpha = it.alpha * greyAlpha) },
                    // Aligned under the title: past the mark and the gap the title Row puts after it.
                    modifier = Modifier.padding(start = BASSPRINT_MARK_ICON_SIZE + voxDims.spacerXs),
                )
            }
            Switch(
                checked = on,
                onCheckedChange = { newValue ->
                    view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    if (isBitPerfect) {
                        showTogglePopup = true
                    } else {
                        onSetEnabled(newValue)
                    }
                },
                // I-ADOPTION-GATED: disable during session adoption; Bit Perfect stays on its checked = x && !isBitPerfect path. A closed gate disables it (I6).
                enabled = dspMutationEnabled && !gated,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = WarmWhiteAccent,
                    checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.4f),
                    uncheckedThumbColor = if (isBitPerfect) DimWhite.copy(alpha = 0.4f) else DimWhite,
                    uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                    uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                ),
            )
        }

        // ---- The gate's reason line (one constant, shown once; not greyed: it must stay readable) and, where a setting lifts the gate, its way out ----
        if (gated) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Text(
                benedictionGateLine(gate)!!,
                style = MaterialTheme.typography.labelSmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.fillMaxWidth(),
            )
            if (gate == BenedictionGate.NOT_LOUDNESS) {
                TextButton(onClick = onOpenNormalizationSettings) {
                    Text(BENEDICTION_GIVE_BACK_NOTE_LINK, color = WarmWhiteAccent)
                }
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // ---- The purpose line, then the slider ----
        Text(
            BENEDICTION_PURPOSE,
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            modifier = Modifier.fillMaxWidth(),
        )
        // The slider: levels 1 … 10, no zero (the toggle owns off). Dimmed and inert while off; coverage never dims it. The
        // release commits and applies in the view model.
        PassageSliderRow(
            title = "Level",
            description = "Each level calls for one decibel more low bass than the last.",
            value = notch,
            max = TemperedPreferenceStore.MAX_NOTCH,
            onCommit = onSetNotch,
            enabled = on && dspMutationEnabled,
            min = TemperedPreferenceStore.MIN_NOTCH,
            valueLabel = { n -> "Level $n" },
            startLabel = "Level ${TemperedPreferenceStore.MIN_NOTCH}",
            // Inert while gated (`on` is false): the row dims itself, as it does while the toggle is off.
        )

        // L5, the passive note: whenever BassPrint is on (so the gate is open) and the give-back cannot flow, one quiet line beneath the slider says so, with a
        // tap-through to the normalization setting. Derived per recomposition from the live selectors; never a prompt.
        if (benedictionShowsGiveBackNote(on, giveBackCanFlow)) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Text(
                BENEDICTION_GIVE_BACK_NOTE,
                style = MaterialTheme.typography.labelSmall,
                color = LocalTextContrastColors.current.tertiary,
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = onOpenNormalizationSettings) {
                Text(BENEDICTION_GIVE_BACK_NOTE_LINK, color = WarmWhiteAccent)
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // ---- The one line for the track now playing, and the applying signal ----
        // A column, not a row: beside a label the centred line squeezed to about 120 dp on Compact and wrapped off the readiness
        // line's axis. The label is transient (a DSD rebuild only) and takes no reserved height; it joins beneath the line.
        // While the gate is closed the reason line above is the one statement (the readout's gated state carries the same constant): the heard line is not repeated.
        if (!gated && readout.heardLine.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    readout.heardLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (readout.applying) {
                    Text(
                        BENEDICTION_APPLYING_TEXT,
                        style = MaterialTheme.typography.labelSmall,
                        color = WarmWhiteAccent,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Under the Penitent gate no coverage is shown: nothing it counts can reach BassPrint there.
        if (gate != BenedictionGate.PENITENT) {
            // ---- Coverage: the readiness count, the cog only while the Backfill work runs, else the governor's reason ----
            val readyLine = benedictionReadyLine(coverage, consentAcknowledged)
            if (readyLine != null) {
                Text(
                    readyLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                // Breathing room between the readiness line and the cog / status below; absent when there is no line.
                Spacer(modifier = Modifier.height(voxDims.spacerSm))
            }
            // The area keeps the sigil's slot height whether or not the cog shows, so nothing jumps when the work starts or stops.
            Column(modifier = Modifier.fillMaxWidth().heightIn(min = COGITATING_SIGIL_INLINE_SLOT_SIZE)) {
                if (backfillRunning) {
                    // The sigil keeps its grammar: label "Measuring", inline-slot size, shown only while the work runs.
                    CogitatingSigil(
                        label = "Measuring",
                        size = COGITATING_SIGIL_INLINE_SLOT_SIZE,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (acquisitionStatus != null) {
                    // The shared status, whatever it is: the queue scan's "Measuring" (no cog here: the cog is the Backfill
                    // work's alone) or the waiting reason.
                    Text(
                        acquisitionStatus.listenerLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.secondary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (benedictionShowsHighSpeedHint(acquisitionStatus)) {
                        Text(
                            BENEDICTION_HIGH_SPEED_HINT,
                            style = MaterialTheme.typography.labelSmall,
                            color = LocalTextContrastColors.current.tertiary,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // ---- The soft gate: the toggle stays available; the tab says what measurement not running means ----
            if (!measurementEnabled) {
                Spacer(modifier = Modifier.height(voxDims.spacerXs))
                Text(
                    BENEDICTION_SOFT_GATE_TEXT,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = onOpenLoudnessManagement) {
                    Text(BENEDICTION_SOFT_GATE_LINK, color = WarmWhiteAccent)
                }
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerMd))
    }
}

/** The colour-level alpha of the gated section's title, mark and tagline (`ReplayGainSection`'s greyed text alpha, 0.35). */
private const val GATED_SECTION_ALPHA = 0.35f
