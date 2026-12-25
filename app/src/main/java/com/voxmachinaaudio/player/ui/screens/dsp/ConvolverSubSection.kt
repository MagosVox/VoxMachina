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

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import com.voxmachinaaudio.player.ui.components.VoxSwitch
import com.voxmachinaaudio.player.ui.util.formatSignedDb
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader
import com.voxmachinaaudio.player.engine.dsp.RESTORE_FALLBACK_IR_NAME
import com.voxmachinaaudio.player.engine.dsp.IrFrameRefusal
import com.voxmachinaaudio.player.engine.dsp.MAX_IR_FILE_BYTES
import com.voxmachinaaudio.player.engine.dsp.formatFixed
import com.voxmachinaaudio.player.engine.dsp.keptRoom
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
 * Convolver sub-section — IR file picker, charts, status badges.
 *
 * Mirrors [ResamplerSubSection]'s visual structure (vertical scroll, dark
 * inset charts, capsule status badges) but the only DSP knobs are:
 *   - LOAD IR FILE (SAF document picker)
 *   - CLEAR
 *   - Master enable toggle (UI-gated under BIT_PERFECT:
 *     no DSP under BP except DVC)
 *
 * Convolver is on or off — there is no bypass state.
 *
 * The "Apply Now" mechanic from EQ + Resampler is present for IR replacement
 * which always goes through session rebuild + reservoir drain.
 *
 * Landscape branches into a two-pane IR
 * management (left) / visualizer (right) split — see the
 * [VoxOrientation.Landscape] branch below. Portrait composition is
 * unaffected by the landscape split.
 */
@Composable
internal fun ConvolverSubSection(
    configuration: ConvolverConfiguration,
    isBitPerfect: Boolean,
    loadedIr: ConvolverIr?,
    loadError: ConvolverIrLoader.LoadResult.Failure?,
    canApply: Boolean,
    applyBlockedReason: String?,
    onApplyNow: () -> Unit,
    onLoadIr: (Uri, String) -> Unit,
    onClearIr: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    /**
     * False during session adoption — gates the enable toggle, Load/Clear/Replace
     * buttons, and Apply Now button. Separate from [isBitPerfect] (which uses its
     * own custom-alpha lockout). Two distinct disable sources, two distinct expressions.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     *
     * Note: Load/Clear/Replace are IR-config actions (not direct hot-swaps) but their
     * callbacks ultimately trigger [applyConvolverHotSwap] and session rebuild — gating
     * them here keeps the UX coherent during adoption.
     */
    dspMutationEnabled: Boolean = true,
    modifier: Modifier = Modifier,
    /** The room the playing or last-stopped heretical session was built with, else null (the engine's fit of [loadedIr] is described). */
    playingRoom: com.voxmachinaaudio.player.ui.viewmodel.HereticalRoom? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val voxDims = LocalVoxDimensions.current

    // The universal "no DSP under BP
    // except DVC" rule. Mirrors EqScreen.kt's "Alteration Forbidden" pattern.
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

    // SAF document picker for WAV files. The OpenDocument contract returns a
    // persistable URI; we take persistable read permission immediately so the
    // saved room can be opened again at the next launch.
    val pickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            // Take persistable read permission so the URI survives a restart.
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Some pickers don't grant persistable permission; the URI
                // will still work for the current session, and at the next launch the room
                // is stated as one that could not be restored.
            }
            val displayName = queryDisplayName(context, uri) ?: PICKER_FALLBACK_IR_NAME
            onLoadIr(uri, displayName)
        }
    }

    // IR management control-desk content.
    // Enable row + (empty state OR active-IR header/Replace/Clear) + inline
    // load-error text. Extracted so both the portrait single column and the
    // landscape left pane compose the exact same slice.
    val controlDeskContent: @Composable () -> Unit = {
        val paneDims = LocalVoxDimensions.current
        EnableRow(
            enabled = configuration.enabled,
            isBitPerfect = isBitPerfect,
            onSetEnabled = { newValue ->
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                if (isBitPerfect) {
                    showTogglePopup = true
                } else {
                    onSetEnabled(newValue)
                }
            },
            dspMutationEnabled = dspMutationEnabled,
        )

        Spacer(modifier = Modifier.height(paneDims.spacerMd))

        if (loadedIr == null) {
            // ---- NO IR LOADED state ----
            EmptyIrState(
                onLoadTap = { pickerLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "*/*")) },
                dspMutationEnabled = dspMutationEnabled,
            )
        } else {
            // ---- ACTIVE IR state ----
            ActiveIrHeader(loadedIr, playingRoom)

            Spacer(modifier = Modifier.height(paneDims.spacerSm))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // I-ADOPTION-GATED: Replace IR / Clear disabled during adoption.
                Button(
                    onClick = { pickerLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "*/*")) },
                    enabled = dspMutationEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1A1A1A),
                        contentColor = WarmWhiteAccent,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("Replace IR") }
                Button(
                    onClick = onClearIr,
                    enabled = dspMutationEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1A1A1A),
                        contentColor = DimWhite,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("Clear") }
            }
        }

        // ---- Load error inline message ----
        if (loadError != null) {
            Spacer(modifier = Modifier.height(paneDims.spacerMd))
            Text(
                text = irLoadFailureMessage(loadError),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFFFA0A0),
                textAlign = TextAlign.Center,
            )
        }
    }

    // ---- Visualizer content (charts + Apply Now overlay + status badges) —
    // only meaningful once an IR is loaded. [showEmptyPlaceholder] is true
    // ONLY for the landscape right pane (a pane can't render nothing — the
    // portrait body never calls this composable at all when loadedIr is
    // null, so portrait stays byte-identical). ----
    val visualizerContent: @Composable (showEmptyPlaceholder: Boolean) -> Unit = { showEmptyPlaceholder ->
        val paneDims = LocalVoxDimensions.current
        val ir = loadedIr
        if (ir != null) {
            // ---- Frequency response chart with Apply Now overlay ----
            // The convolver joins the DspApplyOrchestrator
            // fleet. Overlay pattern + visuals mirror ResamplerSubSection
            // verbatim — same gradient, same button geometry, same
            // hide-vs-grey-with-reason semantics driven by the orchestrator's
            // button-state derivation in the ViewModel.
            // paneDims.dspChartHeight — content-minimum legibility threshold, bucket-driven
            // per bucket (150/180/200dp C/R/L).
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(paneDims.dspChartHeight),
            ) {
                ConvolverFrequencyChart(
                    samples = ir.samples,
                    channels = ir.channels,
                    sampleRateHz = ir.finalRateHz,
                    modifier = Modifier.fillMaxSize(),
                )

                AnimatedVisibility(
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

            Spacer(modifier = Modifier.height(paneDims.spacerMd))

            // ---- Impulse response chart ----
            // paneDims.dspChartHeight — content-minimum legibility threshold, bucket-driven.
            ConvolverImpulseChart(
                samples = ir.samples,
                channels = ir.channels,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(paneDims.dspChartHeight),
            )

            Spacer(modifier = Modifier.height(paneDims.spacerMd))

            // ---- Status badges ----
            StatusBadges(
                configuration = configuration,
                loadedIr = ir,
                isBitPerfect = isBitPerfect,
            )
        } else if (showEmptyPlaceholder) {
            // Landscape-only: the right pane can't be left visually empty
            // when no IR is loaded (S2b requires SOME right-pane content).
            // This is a static placeholder, not new DSP behavior.
            Text(
                text = "Load an impulse response to see its frequency response and impulse waveform.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.quaternary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = paneDims.spacerMd),
            )
        }
    }

    if (voxDims.orientation == VoxOrientation.Landscape) {
        // Landscape two-pane split.
        // LEFT: IR management (enable row, empty/active-IR state, Replace/Clear).
        // RIGHT: charts + badges (or a static placeholder when no IR is loaded).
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
                    controlDeskContent()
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
                    visualizerContent(true)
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

            controlDeskContent()

            if (loadedIr != null) {
                Spacer(modifier = Modifier.height(voxDims.spacerMd))
                visualizerContent(false)
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

/**
 * The listener's sentence for a failed IR load: what the file lacks, stated plainly. It takes the whole failure: the frame refusal
 * states the file's own length, rate and the limit, which the reason alone does not carry. A failed startup restore (the file could not be opened,
 * or not in time) is one sentence: a lead naming the saved file (or, nameless, the room last loaded), ": ", then the cause, which
 * is [irLoadCauseMessage] with its first letter lowered.
 */
internal fun irLoadFailureMessage(failure: ConvolverIrLoader.LoadResult.Failure): String {
    val cause = irLoadCauseMessage(failure)
    if (!failure.restore) return cause
    val name = failure.name?.takeIf { it != PICKER_FALLBACK_IR_NAME }
    val lead = if (name != null) {
        "“$name”, the impulse response last loaded, could not be restored"
    } else {
        "The impulse response last loaded could not be restored"
    }
    return lead + ": " + cause.replaceFirstChar { it.lowercaseChar() }
}

/** The name the picker gives a file whose own name cannot be read; a restore treats it as no name. */
internal const val PICKER_FALLBACK_IR_NAME = RESTORE_FALLBACK_IR_NAME

private fun irLoadCauseMessage(failure: ConvolverIrLoader.LoadResult.Failure): String = when (failure.reason) {
    ConvolverIrLoader.FailureReason.UNREADABLE ->
        "The file could not be read as an impulse response, and nothing was loaded."
    ConvolverIrLoader.FailureReason.BAD_RIFF_MAGIC ->
        "The file is not a WAV file, and nothing was loaded."
    ConvolverIrLoader.FailureReason.TRUNCATED ->
        "The file ends before its audio data does, and nothing was loaded."
    ConvolverIrLoader.FailureReason.MISSING_FMT_CHUNK ->
        "The WAV file does not describe its own format, and nothing was loaded."
    ConvolverIrLoader.FailureReason.MISSING_DATA_CHUNK ->
        "The WAV file holds no audio data, and nothing was loaded."
    ConvolverIrLoader.FailureReason.UNSUPPORTED_FORMAT ->
        "The WAV file uses a sample format the convolver does not read, and nothing was loaded."
    ConvolverIrLoader.FailureReason.BAD_CHANNEL_COUNT ->
        "The convolver reads mono or stereo impulse responses only, and this file has another channel count; nothing was loaded."
    ConvolverIrLoader.FailureReason.BAD_SAMPLE_RATE ->
        "The file states a sample rate the convolver cannot use, and nothing was loaded."
    ConvolverIrLoader.FailureReason.TOO_MANY_FRAMES ->
        failure.frameRefusal?.let(::frameRefusalSentence)
            ?: "The impulse response is longer than the convolver reads, and nothing was loaded."
    ConvolverIrLoader.FailureReason.TOO_MANY_BYTES ->
        "The file is larger than the ${MAX_IR_FILE_BYTES / (1024 * 1024)} MiB the convolver reads; an impulse response it accepts is at most " +
            "${groupedFrames(ConvolverIrLoader.MAX_FILE_FRAMES.toLong())} frames long, and nothing was loaded."
    ConvolverIrLoader.FailureReason.EMPTY_IR ->
        "The file holds no impulse response to convolve, and nothing was loaded."
    ConvolverIrLoader.FailureReason.RESAMPLE_FAILED ->
        "The impulse response could not be fitted to the session's sample rate, and nothing was loaded."
    ConvolverIrLoader.FailureReason.STEREO_IR_MONO_SIGNAL ->
        "A stereo impulse response does not apply to a mono signal, and nothing was loaded."
    ConvolverIrLoader.FailureReason.UNAVAILABLE ->
        "The file could not be opened or read (it may have been moved or deleted, its storage may be unavailable, " +
            "or the Engine's access to it may be gone), and nothing was loaded."
    ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME ->
        "The file could not be opened in time when playback started, and nothing was loaded; the impulse response is still saved, " +
            "and loading the file again restores it."
}

/**
 * The frame refusal's sentence. The refusal is by frames, so the frames are the figure that tells the file from the limit (a file
 * of 262,145 frames at 44.1 kHz and the limit both read 5.94 s); the times are at the file's own rate.
 */
private fun frameRefusalSentence(refusal: IrFrameRefusal): String {
    val rate = refusal.rateHz
    val rateKhz = formatFixed(rate / 1000.0, 3).trimEnd('0').trimEnd('.')
    val fileSeconds = formatFixed(refusal.frames.toDouble() / rate, 2)
    val limitSeconds = formatFixed(ConvolverIrLoader.MAX_FILE_FRAMES.toDouble() / rate, 2)
    return "The impulse response is ${groupedFrames(refusal.frames)} frames long, $fileSeconds s at its $rateKhz kHz rate; " +
        "the convolver reads at most ${groupedFrames(ConvolverIrLoader.MAX_FILE_FRAMES.toLong())} frames, " +
        "$limitSeconds s at that rate, and nothing was loaded."
}

private fun groupedFrames(frames: Long): String = String.format(java.util.Locale.ROOT, "%,d", frames)

@Composable
private fun EmptyIrState(
    onLoadTap: () -> Unit,
    /**
     * False during session adoption — gates the Load IR File button.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0A0A0A), RoundedCornerShape(12.dp))
            .padding(voxDims.spacerMd),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "NO IR LOADED",
                style = MaterialTheme.typography.labelLarge,
                color = LocalTextContrastColors.current.tertiary,
            )
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            Button(
                onClick = onLoadTap,
                // I-ADOPTION-GATED: loading an IR triggers applyConvolverHotSwap — gate it.
                enabled = dspMutationEnabled,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF1A1A1A),
                    contentColor = WarmWhiteAccent,
                ),
            ) { Text("Load IR File") }
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Text(
                text = "Convolution applies a custom filter from a WAV impulse " +
                    "response file. Use AutoEQ, Oratory1990, or REW exports.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.quaternary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ActiveIrHeader(ir: ConvolverIr, playingRoom: com.voxmachinaaudio.player.ui.viewmodel.HereticalRoom?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0A0A0A), RoundedCornerShape(12.dp))
            .border(1.dp, WarmWhiteAccent.copy(alpha = 0.15f), RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column {
            Text(
                "ACTIVE IMPULSE RESPONSE",
                style = MaterialTheme.typography.labelSmall,
                color = WarmWhiteAccent.copy(alpha = 0.6f),
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                ir.displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Spacer(modifier = Modifier.height(2.dp))
            val channelLabel = if (ir.channels == 1) "mono" else "stereo"
            // A session still playing a previously loaded file does not describe this one.
            val playing = playingRoom?.takeIf { it.fileRateHz == ir.originalRateHz && it.fileFrames == ir.rawSamples.size / ir.channels }
            val taps = playing?.taps ?: ir.taps
            val rateHz = playing?.rateHz ?: ir.finalRateHz
            val rateLabel = if (ir.originalRateHz != rateHz) {
                "${ir.originalRateHz / 1000} kHz → ${rateHz / 1000} kHz"
            } else {
                "${rateHz / 1000} kHz"
            }
            val peakLabel = if (ir.peakGainDb.isFinite()) {
                // One locale for the whole sentence: the figures are Locale.ROOT, as the kept-room label's are.
                val at = ir.peakGainHz?.let { " at ${formatFixed(it.toDouble(), 0)} Hz" }.orEmpty()
                "${formatSignedDb(ir.peakGainDb)} dB peak gain$at"
            } else {
                "silent"
            }
            // The cut, stated: appended only where the kept room is shorter than its file.
            val keptLabel = (if (playing != null) playing.kept else ir.keptRoom())?.takeIf { it.cut }?.let { " · ${it.keptOfFileLabel()} kept" }.orEmpty()
            Text(
                "$taps taps · $channelLabel · $rateLabel · $peakLabel$keptLabel",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }
    }
}

@Composable
private fun EnableRow(
    enabled: Boolean,
    isBitPerfect: Boolean,
    onSetEnabled: (Boolean) -> Unit,
    dspMutationEnabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(
                "Enable Convolver",
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled && !isBitPerfect) WarmWhiteAccent else LocalTextContrastColors.current.lead,
            )
            Text(
                "Master switch — instantiates processor on next track",
                style = MaterialTheme.typography.labelSmall,
                color = LocalTextContrastColors.current.tertiary,
            )
        }
        // BP gating mirrors EqScreen.kt — switch is forced off
        // under BP, tap shows the "Alteration Forbidden" dialog (handled by
        // the parent composable's showTogglePopup state).
        // I-ADOPTION-GATED: separate adoption gate via dspMutationEnabled.
        // BP stays on its checked=x&&!isBitPerfect path; two distinct disable sources.
        VoxSwitch(
            checked = enabled && !isBitPerfect,
            onCheckedChange = onSetEnabled,
            enabled = dspMutationEnabled,
            dimThumbWhenOff = isBitPerfect,
        )
    }
}

/**
 * The convolver status tag's word. It follows the switch beside it
 * (`checked = enabled && !isBitPerfect`): CONVOLVING only when the room is set on
 * and BIT_PERFECT is not in force, otherwise DISABLED.
 */
internal fun convolverStatusWord(enabled: Boolean, isBitPerfect: Boolean): String =
    if (enabled && !isBitPerfect) "CONVOLVING" else "DISABLED"

@Composable
private fun StatusBadges(
    configuration: ConvolverConfiguration,
    loadedIr: ConvolverIr,
    isBitPerfect: Boolean,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusBadge(
            convolverStatusWord(configuration.enabled, isBitPerfect),
            if (configuration.enabled && !isBitPerfect) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
        )
        StatusBadge("${loadedIr.taps}-TAP", WarmWhiteAccent)
        StatusBadge(
            if (loadedIr.channels == 2) "STEREO IR" else "MONO IR",
            WarmWhiteAccent,
        )
    }
}

/** Look up the display-name column for a SAF URI; falls back to last path segment. */
private fun queryDisplayName(context: android.content.Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    } catch (_: Throwable) {
        uri.lastPathSegment
    }
}
