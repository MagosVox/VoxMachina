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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import com.voxmachinaaudio.player.ui.components.VoxSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.rememberAlterationForbiddenText
import com.voxmachinaaudio.player.ui.screens.settings.PassageSliderRow
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/** Height of the pinned Apply Now overlay; the scrolling column ends in a spacer of at least this height. */
private val APPLY_OVERLAY_HEIGHT = 75.dp

/**
 * Crossfeed sub-section — BS2B preset selector (three presets and Custom, with its two
 * sliders) and enable toggle.
 *
 * Layout mirrors [ConvolverSubSection]'s visual structure: dark background,
 * enable row with BP gating, preset radio group, and Apply Now overlay.
 * Crossfeed is on or off — no bypass state (same doctrine as Convolver
 * has).
 *
 * The "Apply Now" mechanic follows the DspApplyOrchestrator fleet pattern:
 * overlay visibility driven by the orchestrator's button-state derivation in the
 * ViewModel. The stage hides when blocked (as EQ's does), so [applyBlockedReason]
 * is null on the live screen; the grey-with-reason branch stays for the shared
 * overlay shape only.
 */
@Composable
fun CrossfeedSubSection(
    configuration: CrossfeedConfiguration,
    isBitPerfect: Boolean,
    canApply: Boolean,
    applyBlockedReason: String?,
    onApplyNow: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onSetPreset: (CrossfeedPreset) -> Unit,
    /** Commits the custom voicing, once per slider release. */
    onSetCustomVoicing: (CrossfeedVoicing) -> Unit,
    /**
     * False during session adoption — gates the enable toggle and Apply Now button.
     * Separate from [isBitPerfect] (which uses its own custom-alpha lockout).
     * Two distinct disable sources, two distinct expressions.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val voxDims = LocalVoxDimensions.current

    // The universal "no DSP under BP
    // except DVC" rule. Mirrors EqScreen.kt / ConvolverSubSection "Alteration
    // Forbidden" pattern.
    var showTogglePopup by remember { mutableStateOf(false) }

    if (showTogglePopup) {
        AlertDialog(
            onDismissRequest = { showTogglePopup = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Alteration Forbidden") },
            text = {
                // Flavor pool per BitPerfectLockoutFlavor.kt; remember{} so the
                // chosen line stays stable for the dialog's lifetime and rolls
                // fresh only on the next open.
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

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.horizontalPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Master enable row (BP-gated) ----
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        "Enable Crossfeed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (configuration.enabled && !isBitPerfect) WarmWhiteAccent else LocalTextContrastColors.current.lead,
                    )
                    Text(
                        "BS2B headphone crossfeed processor",
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalTextContrastColors.current.tertiary,
                    )
                }
                VoxSwitch(
                    checked = configuration.enabled && !isBitPerfect,
                    onCheckedChange = { newValue ->
                        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        if (isBitPerfect) {
                            showTogglePopup = true
                        } else {
                            onSetEnabled(newValue)
                        }
                    },
                    // I-ADOPTION-GATED: disable during session adoption.
                    // BP stays on its checked=x&&!isBitPerfect path; two distinct disable sources.
                    enabled = dspMutationEnabled,
                    dimThumbWhenOff = isBitPerfect,
                )
            }

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            // ---- Preset radio group ----
            // I-ADOPTION-GATED: preset rows are non-interactive during adoption.
            // PresetRow uses `enabled` for both onClick guard and visual dimming — AND all three gates.
            val presetEnabled = configuration.enabled && !isBitPerfect && dspMutationEnabled
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CrossfeedPreset.entries.forEach { preset ->
                    val description = when (preset) {
                        CrossfeedPreset.LOW -> "Minimal crossfeed, preserves stereo width"
                        CrossfeedPreset.MEDIUM -> "Balanced crossfeed, speaker-like imaging"
                        CrossfeedPreset.HIGH -> "Aggressive crossfeed, relaxed listening"
                        CrossfeedPreset.CUSTOM -> "Your own cut frequency and separation, set below"
                    }
                    PresetRow(
                        preset = preset,
                        description = description,
                        selected = configuration.preset == preset,
                        enabled = presetEnabled,
                        onSelect = { onSetPreset(preset) },
                    )
                }
            }

            // ---- Custom voicing sliders ----
            // Always shown, never hidden; greyed unless Custom is chosen and the preset rows' three gates are open.
            // Each commits once on release. The engine lane's running filter changes on release and the non-USB lane
            // rebuilds shortly after; Apply Now drains the audio already buffered.
            // The sliders show the voicing in force, resolved as the processor resolves it: the chosen preset's own
            // voicing, else the stored custom voicing (under Custom). A commit is only possible under Custom and
            // builds from the stored custom voicing, so a preset's numbers reach custom only by the listener's drag.
            // Each row's local echo is keyed on the shown detent, so a preset change moves the thumb.
            val custom = configuration.custom
            val shown = configuration.preset.voicing ?: custom
            val customEnabled = presetEnabled && configuration.preset == CrossfeedPreset.CUSTOM
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            PassageSliderRow(
                title = "Cut frequency",
                description = "Below this frequency, sound from one side is blended into the other ear.",
                value = CrossfeedSliderGrid.detentForCutHz(shown.cutHz),
                max = CrossfeedSliderGrid.CUT_DETENT_COUNT - 1,
                onCommit = { detent ->
                    onSetCustomVoicing(CrossfeedVoicing.of(CrossfeedSliderGrid.cutHzForDetent(detent), custom.levelTenthsDb))
                },
                enabled = customEnabled,
                valueLabel = { detent -> "${CrossfeedSliderGrid.cutHzForDetent(detent)} Hz" },
                startLabel = "${CrossfeedVoicing.MIN_CUT_HZ} Hz",
            )
            // Raw order: 1 dB at the left is the strongest crossfeed, 15 dB at the right the mildest.
            val lastLevelDetent = CrossfeedSliderGrid.LEVEL_DETENT_COUNT - 1
            PassageSliderRow(
                title = "Separation",
                description = "How far apart the two ears stay in the bass. Less separation is a stronger crossfeed.",
                value = CrossfeedSliderGrid.detentForLevelTenths(shown.levelTenthsDb),
                max = lastLevelDetent,
                onCommit = { detent ->
                    onSetCustomVoicing(CrossfeedVoicing.of(custom.cutHz, CrossfeedSliderGrid.levelTenthsForDetent(detent)))
                },
                enabled = customEnabled,
                valueLabel = { detent -> crossfeedSeparationLabel(detent, lastLevelDetent) },
                startLabel = crossfeedSeparationLabel(0, lastLevelDetent),
            )

            // Keeps the last slider clear of the pinned Apply Now overlay, then the usual tail.
            // Unconditional, so the layout does not jump when the overlay appears.
            Spacer(modifier = Modifier.height(APPLY_OVERLAY_HEIGHT + 32.dp))
        }

        // ---- Apply Now overlay ----
        // Pinned to the screen's foot over the content, so it is never scrolled out of view.
        // Same gradient and geometry as the resampler's and convolver's, driven by the
        // orchestrator's button-state derivation in the ViewModel. Like EQ's, it hides when
        // blocked, so the grey-with-reason branch below is not reached on the live screen.
        AnimatedVisibility(
            visible = canApply || applyBlockedReason != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(APPLY_OVERLAY_HEIGHT)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xDD000000))
                        )
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (canApply) {
                        Button(
                            onClick = onApplyNow,
                            // I-ADOPTION-GATED: disable during session adoption.
                            enabled = dspMutationEnabled,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A2A2A),
                                contentColor = WarmWhiteAccent,
                            ),
                        ) {
                            Text("Apply Now")
                        }
                        Text(
                            if (dspMutationEnabled) "Press to apply changes now"
                            else "Session initialising…",
                            style = MaterialTheme.typography.labelSmall,
                            color = LocalTextContrastColors.current.tertiary,
                            fontSize = 10.sp,
                        )
                    } else if (applyBlockedReason != null) {
                        Button(
                            onClick = {},
                            enabled = false,
                            colors = ButtonDefaults.buttonColors(
                                disabledContainerColor = Color(0xFF1A1A1A),
                                disabledContentColor = DimWhite.copy(alpha = 0.3f),
                            ),
                        ) {
                            Text("Apply Now")
                        }
                        Text(
                            applyBlockedReason,
                            style = MaterialTheme.typography.labelSmall,
                            color = LocalTextContrastColors.current.quaternary,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
        }
    }
}

/** The separation slider's worded value: tenths shown as decibels, the two ends named for what they do. */
private fun crossfeedSeparationLabel(detent: Int, lastDetent: Int): String {
    val tenths = CrossfeedSliderGrid.levelTenthsForDetent(detent)
    val figure = "${tenths / 10}.${tenths % 10} dB"
    return when (detent) {
        0 -> "$figure, strongest"
        lastDetent -> "$figure, mildest"
        else -> figure
    }
}

@Composable
private fun PresetRow(
    preset: CrossfeedPreset,
    description: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = { if (enabled) onSelect() },
            colors = RadioButtonDefaults.colors(
                selectedColor = WarmWhiteAccent,
                unselectedColor = if (enabled) DimWhite else DimWhite.copy(alpha = 0.3f),
                disabledSelectedColor = WarmWhiteAccent.copy(alpha = 0.4f),
                disabledUnselectedColor = DimWhite.copy(alpha = 0.3f),
            ),
        )
        Spacer(modifier = Modifier.width(voxDims.spacerSm))
        Column {
            Text(
                preset.label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) SoftWhite else DimWhite.copy(alpha = 0.4f),
            )
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) DimWhite else DimWhite.copy(alpha = 0.3f),
            )
        }
    }
}
