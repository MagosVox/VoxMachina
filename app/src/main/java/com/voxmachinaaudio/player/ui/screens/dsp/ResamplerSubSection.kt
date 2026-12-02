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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.rememberAlterationForbiddenText
import com.voxmachinaaudio.player.ui.components.StatusBadge
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation

/**
 * Resampler sub-section — card grid, frequency/impulse charts, Apply Now, status badges.
 * The filter mode selector carries the universal "no DSP under BP except DVC" UI gate.
 *
 * Landscape branches into a two-pane control
 * desk (mode cards, each with its own inline explanation) / visualizer
 * (charts) split — see the [VoxOrientation.Landscape] branch below.
 */
@Composable
fun ResamplerSubSection(
    currentMode: ResamplerFilterMode,
    isBitPerfect: Boolean,
    onModeSelected: (ResamplerFilterMode) -> Unit,
    coefficients: FloatArray?,
    frequencyResponseDb: FloatArray?,
    isResampling: Boolean,
    sourceRateHz: Int?,
    targetRateHz: Int?,
    displaySampleRateHz: Int,
    isSessionActive: Boolean,
    canApply: Boolean,
    applyBlockedReason: String?,
    onApplyNow: () -> Unit,
    /**
     * False during session adoption — gates the mode card clicks and Apply Now button.
     * Kept SEPARATE from [isBitPerfect] / [isLocked] to preserve BP-lock semantics
     * (which use the "Alteration Forbidden" popup path, not Material3 disabled styling).
     * Two distinct disable sources, two distinct expressions.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
    /** False while a filter-mode change is in flight (one per second, none overtaking another): greys the mode cards only, as the fidelity pickers grey. Apply Now is not its concern. */
    modeChangeEnabled: Boolean = true,
    /** The mode that RUNS, when it differs from [currentMode] (the listener's choice). Null: the same. */
    runningMode: ResamplerFilterMode? = null,
    /** The sample rate, Hz, the plotted stage's taps are spaced at; 0 when no stage is plotted. */
    impulseSampleRateHz: Int = 0,
    /** Which stage the impulse chart draws, declared (e.g. "FFT lowpass stage"). */
    impulseLabel: String? = null,
    /** What the frequency chart plots, plainly (the conversion, the reference, the floor); or why it is empty. */
    chartCaption: String? = null,
    /** The "kept" confession: the running mode differs from the one chosen because the change was refused. */
    keptLine: String? = null,
    /** The fallback confession: the stored filter mode was unknown and a fallback plays. */
    persistedFallbackLine: String? = null,
    /** The running pair's declared figures (measured passband ripple, -3 dB point, phase deviation) for a minimum-phase mode; null otherwise. */
    declaredFiguresLine: String? = null,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val voxDims = LocalVoxDimensions.current

    // The universal "no DSP under BP
    // except DVC" rule. Mirrors EqScreen.kt's "Alteration Forbidden" pattern.
    // The resampler's filter mode is a DSP toggle (it changes how DSP would
    // behave for any non-BP playback) and is therefore disallowed under BP
    // even though no resampling is happening at this moment under BP (BP
    // either matches the source rate or rejects the track).
    // isBitPerfect is session-static — passed from the call site, derived from
    // device.regimeSelection.policy at session-open time (Iron Seal fix).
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

    // Shared mode-card tap handler.
    // One closure serves topRow / bottomRow; both the portrait grid and the landscape control desk
    // (single column, per-mode explanations) call this exact same closure.
    val onCardTap: (ResamplerFilterMode) -> Unit = { mode ->
        // A greyed card (change in flight) is dead: no haptic, no tap.
        if (modeChangeEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        // I-ADOPTION-GATED: silently ignore mode-card taps during adoption.
        // Visual treatment is ModeCard's alpha(0.55f); this catches the
        // sub-ms latency-edge tap.
        if (dspMutationEnabled && modeChangeEnabled) {
            if (isBitPerfect) {
                showTogglePopup = true
            } else {
                onModeSelected(mode)
            }
        }
    }

    // ---- Visualizer content (freq chart + Apply Now overlay, impulse chart,
    // status badges) — extracted so both the portrait single column and the
    // landscape right pane compose the exact same slice. ----
    val visualizerContent: @Composable () -> Unit = {
        val paneDims = LocalVoxDimensions.current
        // ---- Frequency response chart with Apply Now overlay ----
        // paneDims.dspChartHeight is a content-minimum legibility threshold for the chart
        // visualization — scales by bucket (150/180/200dp C/R/L).
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(paneDims.dspChartHeight),
        ) {
            ResamplerFrequencyChart(
                dBPoints = frequencyResponseDb,
                axisMaxHz = if (sourceRateHz != null && targetRateHz != null) {
                    maxOf(sourceRateHz, targetRateHz) / 2f
                } else {
                    displaySampleRateHz / 2f
                },
                markersHz = listOfNotNull(sourceRateHz, targetRateHz).map { it / 2f },
                modifier = Modifier.fillMaxSize(),
            )

            // Apply Now overlay — mirrors EQ Apply pattern.
            // Visibility honors the orchestrator's button state via the
            // canApply / applyBlockedReason inputs (which the parent computes
            // from `resamplerButtonState`). Both inputs are null/false when
            // the orchestrator says HIDDEN — including when the 30s
            // visibility timeout has fired — so the overlay vanishes
            // entirely instead of rendering an empty dark gradient or a
            // stale grey-with-reason button.
            androidx.compose.animation.AnimatedVisibility(
                visible = canApply || applyBlockedReason != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(75.dp)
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

        if (chartCaption != null) {
            Spacer(modifier = Modifier.height(paneDims.spacerXs))
            Text(
                text = chartCaption,
                style = MaterialTheme.typography.labelSmall,
                color = LocalTextContrastColors.current.tertiary,
                fontSize = 10.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(modifier = Modifier.height(paneDims.spacerMd))

        // ---- Impulse response chart ----
        // paneDims.dspChartHeight — content-minimum legibility threshold, bucket-driven.
        ResamplerImpulseChart(
            coefficients = coefficients,
            sampleRateHz = impulseSampleRateHz,
            label = impulseLabel,
            modifier = Modifier
                .fillMaxWidth()
                .height(paneDims.dspChartHeight),
        )

        Spacer(modifier = Modifier.height(paneDims.spacerMd))

        // ---- Status badges (live mode, not session truth) ----
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isResampling && sourceRateHz != null && targetRateHz != null) {
                StatusBadge("RESAMPLING", WarmWhiteAccent)
                StatusBadge("$sourceRateHz\u2009\u2192\u2009$targetRateHz Hz", WarmWhiteAccent)
                // The badge names the mode that RUNS; the cards above show the listener's choice.
                StatusBadge((runningMode ?: currentMode).label.uppercase(), WarmWhiteAccent)
            } else if (isSessionActive) {
                StatusBadge("RATE MATCHED", DimWhite.copy(alpha = 0.4f))
            } else {
                StatusBadge("IDLE", DimWhite.copy(alpha = 0.4f))
            }
        }

        // ---- Confessions: the fact plain, the words elevated ----
        // The stored-mode fallback is shown only while the controls are live: under Bit Perfect the cards are locked
        // and no resampling runs, so "it plays in X" is never asserted on such a session.
        listOfNotNull(keptLine, persistedFallbackLine?.takeUnless { isBitPerfect }).forEach { line ->
            Spacer(modifier = Modifier.height(paneDims.spacerXs))
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = paneDims.spacerSm),
            )
        }
    }

    if (voxDims.orientation == VoxOrientation.Landscape) {
        // Landscape two-pane split.
        // LEFT (control desk): the 2×2 mode cards collapsed to a single
        // scrolling column, each card with its OWN inline per-mode
        // explanation (portrait shows only
        // the ACTIVE mode's explanation below the grid; landscape shows all
        // four, since the narrow left pane makes a single column natural and
        // there is room to explain every choice at once).
        // RIGHT (visualizer): frequency + impulse charts, unchanged.
        TwoPaneHost(
            spec = TwoPaneSpecs.Dsp,
            modifier = modifier,
            left = {
                val paneDims = LocalVoxDimensions.current
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = paneDims.horizontalPadding),
                ) {
                    Spacer(modifier = Modifier.height(paneDims.spacerSm))
                    ResamplerFilterMode.entries.forEach { mode ->
                        ModeCard(
                            mode = mode,
                            isActive = mode == currentMode,
                            isLocked = isBitPerfect,
                            onClick = { onCardTap(mode) },
                            modifier = Modifier.fillMaxWidth(),
                            dspMutationEnabled = dspMutationEnabled && modeChangeEnabled,
                        )
                        Spacer(modifier = Modifier.height(paneDims.spacerXs))
                        Text(
                            text = modeExplanation(mode, declaredFiguresLine.takeIf { mode == (runningMode ?: currentMode) }),
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = paneDims.spacerXs),
                        )
                        Spacer(modifier = Modifier.height(paneDims.spacerSm))
                    }
                    Spacer(modifier = Modifier.height(32.dp))
                }
            },
            right = {
                val paneDims = LocalVoxDimensions.current
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = paneDims.horizontalPadding),
                ) {
                    Spacer(modifier = Modifier.height(paneDims.spacerSm))
                    visualizerContent()
                    Spacer(modifier = Modifier.height(32.dp))
                }
            },
        )
    } else {
        Column(
            modifier = modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.horizontalPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- 2x2 Mode card grid ----
            val modes = ResamplerFilterMode.entries
            val topRow = modes.take(2)
            val bottomRow = modes.drop(2)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                topRow.forEach { mode ->
                    ModeCard(
                        mode = mode,
                        isActive = mode == currentMode,
                        // isLocked = BP lockout path (shows "Alteration Forbidden" popup,
                        // custom-alpha style). Adoption gate is a SEPARATE condition — two
                        // distinct disable sources, two distinct expressions.
                        isLocked = isBitPerfect,
                        onClick = { onCardTap(mode) },
                        modifier = Modifier.weight(1f),
                        dspMutationEnabled = dspMutationEnabled && modeChangeEnabled,
                    )
                }
            }
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                bottomRow.forEach { mode ->
                    ModeCard(
                        mode = mode,
                        isActive = mode == currentMode,
                        isLocked = isBitPerfect,
                        onClick = { onCardTap(mode) },
                        modifier = Modifier.weight(1f),
                        dspMutationEnabled = dspMutationEnabled && modeChangeEnabled,
                    )
                }
            }

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Explanatory note (updates per mode) ----
            // Fixed min height prevents layout shift when switching between
            // descriptions of different lengths.
            Text(
                text = modeExplanation(currentMode, declaredFiguresLine.takeIf { currentMode == (runningMode ?: currentMode) }),
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .defaultMinSize(minHeight = 90.dp),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            visualizerContent()

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

@Composable
private fun ModeCard(
    mode: ResamplerFilterMode,
    isActive: Boolean,
    isLocked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * False during session adoption — reduces card alpha to 0.55f so the dead-tap is
     * visually signposted. Kept SEPARATE from [isLocked] (BP path) per the BP-separation
     * rule: isLocked uses text-color dimming, not Modifier.alpha; two distinct disable
     * expressions, two distinct visual treatments.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
) {
    // Canonical pill geometry: 8dp matches the DspScreen top-row pills and the
    // Material3 FilterChip default used in LibraryScreen and EqScreen. Sharper,
    // more rectangular — one geometry across every selector pill in the app.
    val cardShape = RoundedCornerShape(8.dp)
    // Under BIT_PERFECT, every card is rendered as locked-and-dim
    // regardless of which mode is "active". The click is still wired so the
    // parent composable can show the "Alteration Forbidden" dialog; we
    // intentionally do NOT use Modifier.clickable(enabled = false) because
    // the parent must still receive the tap to show feedback.
    val borderAlpha = when {
        isLocked -> 0.10f
        isActive -> 0.30f
        else -> 0.15f
    }
    val borderColor = if (isActive && !isLocked) WarmWhiteAccent.copy(alpha = borderAlpha)
        else DimWhite.copy(alpha = borderAlpha)
    val backgroundModifier = if (isActive && !isLocked) {
        Modifier.background(WarmWhiteAccent.copy(alpha = 0.06f), cardShape)
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .alpha(if (dspMutationEnabled) 1f else 0.55f)
            .then(backgroundModifier)
            .border(1.dp, borderColor, cardShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        val textColor = when {
            isLocked -> DimWhite.copy(alpha = 0.25f)
            isActive -> WarmWhiteAccent
            else -> DimWhite.copy(alpha = 0.5f)
        }
        Text(
            text = mode.label,
            style = MaterialTheme.typography.labelMedium,
            color = textColor,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * What each mode IS and what the Engine holds it to, and nothing it has not measured. Mode-qualified: "parity with libsoxr VHQ" is claimed only for the measures a mode is held to. No taste, no audibility;
 * the figures of the running session (stages, taps, delay, passband edge) are the Pipeline Card's and the
 * diagnostics', read from the built resampler.
 */
internal fun modeExplanation(mode: ResamplerFilterMode, declaredFigures: String? = null): String =
    modeExplanationBase(mode) + (declaredFigures?.let { " $it" } ?: "")

private fun modeExplanationBase(mode: ResamplerFilterMode): String = when (mode) {
    ResamplerFilterMode.MATHEMATICAL ->
        "Linear phase: every frequency is delayed alike, so a transient keeps its shape, with its ringing on " +
            "both sides of it. The Engine builds it as a cascade of an FFT lowpass stage, a short polyphase " +
            "stage and halfbands. Across 272 rate pairs, no quality measure it is held to is inferior to " +
            "libsoxr’s VHQ beyond the bench’s tolerance; its cost is about 0.98 times VHQ’s at the median, " +
            "on one device, and above VHQ’s on 106 of the 272 pairs."
    ResamplerFilterMode.MINIMUM_PHASE ->
        "Minimum phase: by its design, a transient’s ringing follows it; as measured, no energy lies before " +
            "the transient above one part in 10¹² of its peak. It is the minimum-phase transform of " +
            "the same stages; its cost is about 1.10 times VHQ’s at the median, on one device, and above VHQ’s " +
            "on 174 of 272 rate pairs. The Engine holds it to stopband, images, alias and distortion, and declares its passband " +
            "ripple to 0.9 of the lower Nyquist, its −3 dB point and its phase deviation as measured."
    ResamplerFilterMode.APODIZING ->
        "Minimum phase with a relaxed passband edge, so the response begins to fall sooner than in Minimum " +
            "Phase. Its cost is about 1.06 times VHQ’s at the median, on one device, and above VHQ’s on 141 of " +
            "272 rate pairs. It is held to the same four measures: stopband, images, alias and distortion, and it declares " +
            "its passband ripple to 0.9 of the lower Nyquist, its −3 dB point and its phase deviation, as measured."
    ResamplerFilterMode.BRICKWALL ->
        "Linear phase, on the same cascade, with a sharper passband edge: more of the band is kept before " +
            "the stopband begins. It is held as Mathematical is held. Its cost is about 1.07 times VHQ’s at the " +
            "median, on one device, and above VHQ’s on 198 of 272 rate pairs."
}
