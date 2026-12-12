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

package com.voxmachinaaudio.player.ui.screens.eq

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlin.math.log10
import kotlin.math.pow

// ---- Graphic Band Row ----

/**
 * @param onGainChanged Called for every drag sample (live curve update).
 * @param onCommit Fired on drag-end so the
 *   engine can flush its 50 ms trailing-edge debounce and commit
 *   synchronously. Slider release is the user's most-recent intent.
 */
@Composable
internal fun GraphicBandRow(
    band: BiquadBand,
    enabled: Boolean,
    onGainChanged: (Float) -> Unit,
    onCommit: () -> Unit = {},
    /**
     * Keyed into this row's own drag/tap `pointerInput` blocks
     * alongside [SimpleSlider]'s so a structural mutation (band list
     * add/remove) cancels an in-flight drag here too, uniformly with
     * [ParametricBandCard]. This row implements its own gesture handling
     * rather than delegating to [SimpleSlider]; the key is still threaded
     * through for the same reason.
     */
    structuralKey: Any? = null,
    /**
     * Invoked
     * `true` at gesture start and `false` at BOTH gesture end and gesture
     * cancel of this row's own drag block. The caller uses this to disable
     * the desk-foot Add/Remove structural-mutation affordance while any drag
     * is in flight anywhere in the band list, so the mutation/stale-drag
     * interleaving is unreachable rather
     * than merely guarded after the fact.
     */
    onDragActiveChanged: ((Boolean) -> Unit)? = null,
) {
    val voxDims = LocalVoxDimensions.current
    var showNumericEntry by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }
    var dragGain by remember { mutableFloatStateOf(band.gainDb) }
    val displayGain = if (isDragging) dragGain else band.gainDb

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Frequency + Q
        Column(modifier = Modifier.width(64.dp)) {
            Text(
                formatFrequency(band.frequency),
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) SoftWhite else DimWhite.copy(alpha = 0.4f),
            )
            Text(
                "Q ${String.format("%.2f", band.q)}",
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite,
            )
        }

        // Gain slider — minimal bar style
        // height(32.dp): full-width continuous control — exempt from 48dp point-target
        // floor. Touch area is governed by vertical travel, not a
        // 48dp square. Not keyed to screen class.
        Box(
            modifier = Modifier
                .weight(1f)
                .height(32.dp)
                .padding(horizontal = voxDims.spacerSm)
                .pointerInput(enabled, structuralKey) {
                    if (!enabled) return@pointerInput
                    // A
                    // coroutine-level cancellation of this pointerInput block
                    // (its keys include structuralKey/enabled; a mid-drag
                    // mode-switch or enabled flip restarts it) skips BOTH
                    // onDragEnd and onDragCancel, so the hoisted drag counter
                    // would wedge above zero. The finally guarantees the
                    // counter is always balanced regardless of how the
                    // gesture detector exits.
                    var dragActive = false
                    try {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                isDragging = true
                                dragActive = true
                                onDragActiveChanged?.invoke(true)
                                val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                dragGain = ((frac * 24f) - 12f).coerceIn(-12f, 12f)
                                onGainChanged(dragGain) // Update curve immediately
                            },
                            onDragEnd = {
                                onGainChanged(dragGain) // Final commit
                                // Slider release pre-empts and flushes any pending
                                // debounce batch.
                                onCommit()
                                isDragging = false
                                dragActive = false
                                onDragActiveChanged?.invoke(false)
                            },
                            onDragCancel = {
                                isDragging = false
                                dragActive = false
                                onDragActiveChanged?.invoke(false)
                            },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                                dragGain = ((frac * 24f) - 12f).coerceIn(-12f, 12f)
                                onGainChanged(dragGain) // Real-time curve update
                            },
                        )
                    } finally {
                        if (dragActive) {
                            dragActive = false
                            onDragActiveChanged?.invoke(false)
                        }
                    }
                }
                .pointerInput(enabled, structuralKey) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val frac = (offset.x / size.width).coerceIn(0f, 1f)
                        val gain = ((frac * 24f) - 12f).coerceIn(-12f, 12f)
                        onGainChanged(gain)
                        // Tap is a discrete commit — flush like a drag-end.
                        onCommit()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // Track background
            Box(modifier = Modifier.fillMaxWidth().height(4.dp)
                .background(DimWhite.copy(alpha = 0.20f), RoundedCornerShape(2.dp)))
            // Filled portion — from center (0dB) to current gain
            val centerFrac = 0.5f
            val gainFrac = (displayGain + 12f) / 24f
            val startFrac = minOf(centerFrac, gainFrac)
            val endFrac = maxOf(centerFrac, gainFrac)
            Box(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier
                    .fillMaxWidth(endFrac)
                    .height(4.dp)
                    .padding(start = (startFrac * 300).dp) // Approximate — use fraction math
                )
            }
            // Simple center-to-gain bar
            Canvas(modifier = Modifier.fillMaxSize()) {
                val barH = 4.dp.toPx()
                val barY = (size.height - barH) / 2
                val centerX = size.width / 2
                val gainX = gainFrac * size.width
                val left = minOf(centerX, gainX)
                val right = maxOf(centerX, gainX)
                drawRect(
                    WarmWhiteAccent,
                    topLeft = Offset(left, barY),
                    size = androidx.compose.ui.geometry.Size(right - left, barH),
                )
                // Thumb dot at gain position
                drawCircle(
                    WarmWhiteAccent,
                    radius = 3.dp.toPx(),
                    center = Offset(gainX, size.height / 2),
                )
            }
        }

        // Gain value — tappable for numeric entry
        Text(
            text = formatGain(displayGain),
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) SoftWhite else DimWhite.copy(alpha = 0.4f),
            modifier = Modifier
                .width(56.dp)
                .clickable(enabled = enabled) { showNumericEntry = true },
            textAlign = TextAlign.End,
        )
    }

    if (showNumericEntry) {
        GainEntryDialog(
            currentGain = band.gainDb,
            // Graphic-mode bands are identified by their center frequency.
            title = formatFrequency(band.frequency),
            onConfirm = { gain ->
                onGainChanged(gain)
                onCommit() // Numeric-entry confirm is a discrete commit.
                showNumericEntry = false
            },
            onDismiss = { showNumericEntry = false },
        )
    }
}

// ---- Simple Slider (minimal bar) ----

@Composable
internal fun SimpleSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChanged: (Float) -> Unit,
    color: Color,
    modifier: Modifier = Modifier,
    logarithmic: Boolean = false,
    bipolar: Boolean = false,
    /** Drag-end / tap commit (flushes EQ debounce). */
    onCommit: () -> Unit = {},
    /**
     * An optional
     * structural-identity key (e.g. band list size) included in this
     * slider's `pointerInput` keys. A structural mutation elsewhere in the
     * list (e.g. a sibling band deleted mid-drag) changes this value,
     * which cancels any in-flight drag/tap gesture at the source instead
     * of letting a stale closure fire against a shifted index afterward.
     */
    structuralKey: Any? = null,
    /**
     * Invoked
     * `true` at gesture start and `false` at BOTH gesture end and gesture
     * cancel. See [GraphicBandRow]'s parameter of the same name for the
     * caller-side contract; both flavors of this row feed the same counter.
     */
    onDragActiveChanged: ((Boolean) -> Unit)? = null,
) {
    val view = LocalView.current
    val fraction = if (logarithmic) {
        val logMin = log10(range.start)
        val logMax = log10(range.endInclusive)
        ((log10(value.coerceIn(range.start, range.endInclusive)) - logMin) / (logMax - logMin))
    } else {
        ((value - range.start) / (range.endInclusive - range.start))
    }.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(enabled, range, logarithmic, structuralKey) {
                if (!enabled) return@pointerInput
                // A
                // coroutine-level cancellation of this pointerInput block
                // (its keys include structuralKey/enabled; a mid-drag
                // mode-switch or enabled flip restarts it) skips BOTH
                // onDragEnd and onDragCancel, so the hoisted drag counter
                // would wedge above zero. The finally guarantees the
                // counter is always balanced regardless of how the
                // gesture detector exits.
                var dragActive = false
                try {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragActive = true
                            onDragActiveChanged?.invoke(true)
                        },
                        onDragEnd = {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onCommit()
                            dragActive = false
                            onDragActiveChanged?.invoke(false)
                        },
                        onDragCancel = {
                            dragActive = false
                            onDragActiveChanged?.invoke(false)
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                            val newValue = if (logarithmic) {
                                val logMin = log10(range.start)
                                val logMax = log10(range.endInclusive)
                                10f.pow(logMin + frac * (logMax - logMin))
                            } else {
                                range.start + frac * (range.endInclusive - range.start)
                            }
                            onValueChanged(newValue.coerceIn(range.start, range.endInclusive))
                        },
                    )
                } finally {
                    if (dragActive) {
                        dragActive = false
                        onDragActiveChanged?.invoke(false)
                    }
                }
            }
            .pointerInput(enabled, range, logarithmic, structuralKey) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val frac = (offset.x / size.width).coerceIn(0f, 1f)
                    val newValue = if (logarithmic) {
                        val logMin = log10(range.start)
                        val logMax = log10(range.endInclusive)
                        10f.pow(logMin + frac * (logMax - logMin))
                    } else {
                        range.start + frac * (range.endInclusive - range.start)
                    }
                    onValueChanged(newValue.coerceIn(range.start, range.endInclusive))
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onCommit() // Tap is a discrete commit.
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val fillAlpha = if (enabled) 1f else 0.3f
        // Track background
        Box(modifier = Modifier.fillMaxWidth().height(3.dp)
            .background(DimWhite.copy(alpha = 0.15f), RoundedCornerShape(1.5.dp)))
        // Filled portion — bipolar fills from center, unipolar from left
        if (bipolar) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val barH = 3.dp.toPx()
                val barY = (size.height - barH) / 2
                val centerX = size.width / 2
                val posX = fraction * size.width
                val left = minOf(centerX, posX)
                val right = maxOf(centerX, posX)
                drawRect(color.copy(alpha = fillAlpha),
                    topLeft = Offset(left, barY),
                    size = androidx.compose.ui.geometry.Size(right - left, barH))
                drawCircle(color.copy(alpha = fillAlpha),
                    radius = 3.dp.toPx(),
                    center = Offset(posX, size.height / 2))
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth(fraction).height(3.dp)
                .background(color.copy(alpha = fillAlpha), RoundedCornerShape(1.5.dp)))
            // Thumb dot
            Box(modifier = Modifier
                .fillMaxWidth(fraction)
                .wrapContentWidth(Alignment.End)
                .size(6.dp)
                .background(color.copy(alpha = fillAlpha),
                    androidx.compose.foundation.shape.CircleShape))
        }
    }
}


/**
 * Preamp slider row — sits directly under the frequency response curve.
 * Same visual language as graphic band gain sliders (WarmWhiteAccent fill,
 * DimWhite background, 4dp bar height). +/-12 dB range.
 */
@Composable
internal fun PreampSliderRow(
    preampDb: Float,
    onPreampChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** Drag-end / tap / numeric-entry commit. */
    onCommit: () -> Unit = {},
) {
    val view = LocalView.current
    val voxDims = LocalVoxDimensions.current
    var isDragging by remember { mutableStateOf(false) }
    var dragGain by remember { mutableFloatStateOf(preampDb) }
    val displayGain = if (isDragging) dragGain else preampDb
    var showNumericEntry by remember { mutableStateOf(false) }

    Row(
        modifier = modifier.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Preamp",
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) SoftWhite else SoftWhite.copy(alpha = 0.4f),
            modifier = Modifier.width(64.dp),
        )

        // height(32.dp): full-width continuous control — exempt from 48dp point-target floor.
        Box(
            modifier = Modifier
                .weight(1f)
                .height(32.dp)
                .padding(horizontal = voxDims.spacerSm)
                .then(
                    if (enabled) Modifier
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    isDragging = true
                                    val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                    dragGain = ((frac * 24f) - 12f).coerceIn(-12f, 12f)
                                    onPreampChanged(dragGain)
                                },
                                onDragEnd = {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onPreampChanged(dragGain)
                                    onCommit() // Slider release flushes pending debounce.
                                    isDragging = false
                                },
                                onDragCancel = { isDragging = false },
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                                    dragGain = ((frac * 24f) - 12f).coerceIn(-12f, 12f)
                                    onPreampChanged(dragGain)
                                },
                            )
                        }
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                val gain = ((frac * 24f) - 12f).coerceIn(-12f, 12f)
                                onPreampChanged(gain)
                                onCommit() // Tap is a discrete commit.
                            }
                        }
                    else Modifier
                ),
            contentAlignment = Alignment.Center,
        ) {
            // Track background
            Box(
                modifier = Modifier.fillMaxWidth().height(4.dp)
                    .background(DimWhite.copy(alpha = 0.20f), RoundedCornerShape(2.dp))
            )
            // Filled portion — from center (0dB) to current preamp
            val centerFrac = 0.5f
            val gainFrac = (displayGain + 12f) / 24f
            val startFrac = minOf(centerFrac, gainFrac)
            val endFrac = maxOf(centerFrac, gainFrac)
            Box(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(endFrac)
                        .height(4.dp)
                        .padding(start = (startFrac * 100).dp.coerceAtMost(500.dp))
                )
                // Active fill
                Canvas(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                    val left = startFrac * size.width
                    val right = endFrac * size.width
                    drawRect(
                        color = WarmWhiteAccent,
                        topLeft = Offset(left, 0f),
                        size = androidx.compose.ui.geometry.Size(right - left, size.height),
                    )
                }
            }
            // Thumb indicator — height(32.dp): continuous control touch area, exempt from 48dp floor.
            val thumbFrac = (displayGain + 12f) / 24f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(32.dp),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cx = thumbFrac * size.width
                    drawCircle(
                        color = WarmWhiteAccent,
                        radius = 6.dp.toPx(),
                        center = Offset(cx, size.height / 2f),
                    )
                }
            }
        }

        // Gain value label — tappable for numeric entry (when enabled)
        Text(
            text = "${formatGain(displayGain)} dB",
            style = MaterialTheme.typography.bodyMedium,
            color = if (!enabled) DimWhite.copy(alpha = 0.4f)
                    else if (kotlin.math.abs(displayGain) >= 0.05f) WarmWhiteAccent else DimWhite,
            modifier = Modifier.width(64.dp).clickable(enabled = enabled) { showNumericEntry = true },
            textAlign = TextAlign.End,
        )
    }

    if (showNumericEntry) {
        GainEntryDialog(
            currentGain = preampDb,
            title = "Preamp",
            onConfirm = { gain -> onPreampChanged(gain); onCommit(); showNumericEntry = false },
            onDismiss = { showNumericEntry = false },
        )
    }
}


/**
 * Collapsible parametric band card.
 *
 * Collapsed: band-label tap-zone (chevron + "Band N") expands/collapses the card.
 *            Inline Hz TextField (20–20000 Hz, validated on Done/focus-loss), gain, Q, bypass toggle.
 * Expanded: full card with type selector, frequency entry, gain/Q sliders, bypass toggle.
 * Card border DimWhite 0.08 alpha, 8dp rounded corners.
 *
 * The [enabled] parameter is the universal "controls may mutate" gate. Phase
 * 0.5 of the Constitutional Amendment wired this to `!isBitPerfect` so the
 * per-band Switch, filter type VoxChip, and gain/Q sliders all respect
 * the universal "no DSP under BP except DVC" rule. The band header Switch
 * and VoxChip honor [enabled] in addition to the sliders that already
 * did.
 */
@Composable
internal fun ParametricBandCard(
    index: Int,
    band: BiquadBand,
    enabled: Boolean,
    onBandChanged: (BiquadBand) -> Unit,
    bandListState: LazyListState? = null,
    /** Drag-end / discrete-commit. */
    onCommit: () -> Unit = {},
    /** See [SimpleSlider]'s `structuralKey` KDoc. Passed through to this card's internal sliders. */
    structuralKey: Any? = null,
    /**
     * See [SimpleSlider]'s
     * `onDragActiveChanged` KDoc. A single instance shared by both of this
     * card's internal sliders (gain and Q) — either slider dragging counts
     * toward the same in-flight-drag total the caller tracks.
     */
    onDragActiveChanged: ((Boolean) -> Unit)? = null,
) {
    val voxDims = LocalVoxDimensions.current
    var expanded by remember { mutableStateOf(false) }
    val typeLabel = when (band.type) {
        FilterType.PEAK -> "Peak"
        FilterType.LOW_SHELF -> "Low Shelf"
        FilterType.HIGH_SHELF -> "High Shelf"
        FilterType.HIGH_PASS -> "High Pass"
        FilterType.LOW_PASS -> "Low Pass"
    }

    // Numeric-entry dialog flags.
    // Frequency uses the shared
    // top-positioned NumpadDialogShell so the band row remains visible
    // beneath the dialog. Tapping the freq / gain / Q readouts in the header
    // opens the matching dialog. OK = commit, tap-outside / back = cancel.
    var showFreqDialog by remember { mutableStateOf(false) }
    var showGainDialog by remember { mutableStateOf(false) }
    var showQDialog by remember { mutableStateOf(false) }
    // bandListState parameter retained on the API for forward-compat; no
    // longer needed for scroll-dismiss now that frequency entry is a
    // dialog (does not anchor to the band row). Unused here.

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .drawBehind {
                drawRoundRect(
                    color = DimWhite.copy(alpha = 0.08f),
                    style = Stroke(width = 1.dp.toPx()),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()),
                )
            }
            .padding(8.dp),
    ) {
        Column {
            // Header row — always visible, tap band-label zone to expand/collapse
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Tap-to-expand restricted to band label (chevron + "Band N")
                Row(
                    modifier = Modifier.clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (expanded) "\u25BC" else "\u25B6",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                        color = LocalTextContrastColors.current.tertiary,
                        modifier = Modifier.width(14.dp),
                    )
                    Text(
                        "Band ${index + 1}",
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalTextContrastColors.current.lead,
                        modifier = Modifier.width(40.dp),
                    )
                }
                Text(
                    typeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = WarmWhiteAccent.copy(alpha = 0.7f),
                    modifier = Modifier.width(64.dp),
                )
                // Frequency display — tap opens FrequencyEntryDialog.
                Box(
                    modifier = Modifier
                        .width(56.dp)
                        .then(
                            if (enabled) Modifier.clickable { showFreqDialog = true } else Modifier
                        ),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = formatFreqInput(band.frequency),
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = if (enabled) SoftWhite else DimWhite.copy(alpha = 0.4f),
                        ),
                    )
                }
                // Gain readout — tap opens GainEntryDialog.
                Text(
                    "${formatGain(band.gainDb)} dB",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (band.gainDb != 0f) SoftWhite else DimWhite,
                    modifier = Modifier
                        .width(56.dp)
                        .then(
                            if (enabled) Modifier.clickable { showGainDialog = true } else Modifier
                        ),
                )
                // Q readout — tap opens QEntryDialog.
                Text(
                    "Q ${String.format("%.2f", band.q)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalTextContrastColors.current.lead,
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (enabled) Modifier.clickable { showQDialog = true } else Modifier
                        ),
                )
                // Per-band enable toggle. Honors the [enabled] gate so that
                // BP locks the band toggle along with the rest of the EQ
                // controls.
                Switch(
                    checked = band.enabled && enabled,
                    onCheckedChange = { if (enabled) onBandChanged(band.copy(enabled = it)) },
                    enabled = enabled,
                    // size(36.dp): Material3 Switch component-internal visual size. Not structural layout.
                    modifier = Modifier.size(36.dp),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = WarmWhiteAccent,
                        checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                        uncheckedThumbColor = DimWhite,
                        uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                        uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                    ),
                )
            }

            // Expanded content — full controls
            if (expanded) {
                Spacer(modifier = Modifier.height(voxDims.spacerSm))

                // Filter type selector + frequency
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterType.entries.forEach { type ->
                        val shortLabel = when (type) {
                            FilterType.PEAK -> "PK"
                            FilterType.LOW_SHELF -> "LS"
                            FilterType.HIGH_SHELF -> "HS"
                            FilterType.HIGH_PASS -> "HP"
                            FilterType.LOW_PASS -> "LP"
                        }
                        VoxChip(
                            selected = band.type == type,
                            onClick = { onBandChanged(band.copy(type = type)) },
                            // Honors the [enabled] gate (BP-locked).
                            enabled = enabled,
                            label = {
                                Text(
                                    shortLabel,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                )
                            },
                        )
                    }
                }

                // Gain slider — full width
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Gain",
                        style = MaterialTheme.typography.labelSmall,
                        color = DimWhite,
                        // Accepted fixed-width table column (out of the bucket
                        // system by design): 40dp aligns the Gain/Q slider rows.
                        // No voxDims field exists for EQ table columns; coin one
                        // before adding a third column of this class.
                        modifier = Modifier.width(40.dp),
                    )
                    SimpleSlider(
                        value = band.gainDb,
                        range = -12f..12f,
                        enabled = enabled,
                        onValueChanged = { onBandChanged(band.copy(gainDb = it)) },
                        color = WarmWhiteAccent,
                        modifier = Modifier.weight(1f).height(28.dp),
                        bipolar = true,
                        onCommit = onCommit,
                        structuralKey = structuralKey,
                        onDragActiveChanged = onDragActiveChanged,
                    )
                    Text(
                        "${formatGain(band.gainDb)} dB",
                        style = MaterialTheme.typography.labelSmall,
                        color = SoftWhite,
                        modifier = Modifier.width(56.dp),
                        textAlign = TextAlign.End,
                        // Defense-in-depth overflow armor
                        // (mirrors EqControlHeader's chip-label guard): if font
                        // scale, glyph substitution, or renderer metrics push the
                        // value past the fixed 56dp cell, it clips on one line
                        // rather than wrapping vertically (F6 digit-stack class).
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                // Q slider — full width
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Q",
                        style = MaterialTheme.typography.labelSmall,
                        color = DimWhite,
                        // Accepted fixed-width table column: same 40dp label
                        // column as Gain above.
                        modifier = Modifier.width(40.dp),
                    )
                    SimpleSlider(
                        value = band.q,
                        range = 0.1f..10f,
                        enabled = enabled,
                        logarithmic = true,
                        onValueChanged = { onBandChanged(band.copy(q = it)) },
                        color = DimWhite,
                        modifier = Modifier.weight(1f).height(28.dp),
                        onCommit = onCommit,
                        structuralKey = structuralKey,
                        onDragActiveChanged = onDragActiveChanged,
                    )
                    Text(
                        String.format("%.2f", band.q),
                        style = MaterialTheme.typography.labelSmall,
                        color = DimWhite,
                        modifier = Modifier.width(56.dp),
                        textAlign = TextAlign.End,
                        // Same armor as the Gain cell
                        // above. The Q string has no spaces, so an overflow here
                        // wraps digit-by-digit (the pixel-verified F6 stack)
                        // without this guard.
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    // Numeric-entry dialog hosts — shared NumpadDialogShell from EqDialogs.kt.
    // Each commits via onBandChanged + onCommit (flush debounce) and closes
    // its flag. Tap-outside / back inside the dialog cancels without commit.
    // Parametric numeric-entry dialog titles carry both the band identity
    // and the parameter under edit, e.g., "Band 1 — Gain", since "Band X" alone is
    // ambiguous about which cell was tapped.
    val bandPrefix = "Band ${index + 1}"
    if (showFreqDialog) {
        FrequencyEntryDialog(
            currentFreq = band.frequency,
            title = "$bandPrefix — Frequency",
            onConfirm = { freq ->
                if (freq != band.frequency) onBandChanged(band.copy(frequency = freq))
                onCommit()
                showFreqDialog = false
            },
            onDismiss = { showFreqDialog = false },
        )
    }
    if (showGainDialog) {
        GainEntryDialog(
            currentGain = band.gainDb,
            title = "$bandPrefix — Gain",
            onConfirm = { gain ->
                if (gain != band.gainDb) onBandChanged(band.copy(gainDb = gain))
                onCommit()
                showGainDialog = false
            },
            onDismiss = { showGainDialog = false },
        )
    }
    if (showQDialog) {
        QEntryDialog(
            currentQ = band.q,
            title = "$bandPrefix — Q",
            onConfirm = { q ->
                if (q != band.q) onBandChanged(band.copy(q = q))
                onCommit()
                showQDialog = false
            },
            onDismiss = { showQDialog = false },
        )
    }
}
