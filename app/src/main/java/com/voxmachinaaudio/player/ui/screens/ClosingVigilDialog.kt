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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.screens.eq.NumpadDialogShell
import com.voxmachinaaudio.player.ui.screens.eq.NumpadState
import com.voxmachinaaudio.player.ui.screens.eq.VoxNumpad
import com.voxmachinaaudio.player.ui.screens.eq.resolveCommit
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.formatTrackDuration
import com.voxmachinaaudio.player.ui.util.rememberSleepTimerRemainingMs
import com.voxmachinaaudio.player.service.PlaybackService
import com.voxmachinaaudio.player.service.SleepTimerState
import kotlinx.coroutines.delay

// ---- Preset model ----

/** Minute values for the Closing Vigil chip grid, in 2×3 layout order. */
private val PRESETS = listOf(15, 30, 45, 60, 75)

/** Sentinel for the Custom chip selection state. */
private const val CUSTOM_INDEX = -1


/**
 * Closing Vigil dialog — sleep timer preset picker.
 *
 * **Shell:** Material3 `AlertDialog` + `auramiteBorder` + `VoxDialogTitle` per `registry.D1`.
 * MatteBlack body. `DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = true)`
 * is mandatory — `dismissOnClickOutside = true` is the backdrop-dismiss path
 * (explicit even though it is Compose's default; behavior under `usePlatformDefaultWidth = false`
 * has varied across Compose versions).
 *
 * **Footer:** state-dependent.
 * - Inactive: `dismissButton` = Cancel, `confirmButton` = Begin.
 * - Active: `dismissButton` = End (cancels timer without pausing), `confirmButton` = Extend.
 * - Backdrop tap / back-press on active dialog: dismisses without acting on timer (timer continues).
 *
 * **Custom duration:** tapping "Custom…" opens [NumpadDialogShell] over this dialog
 * (dialog-over-dialog, z-ordered natively by Android window manager). The numpad commit
 * handler clamps the result to `[SLEEP_TIMER_MIN_MINUTES, SLEEP_TIMER_MAX_MINUTES]` before
 * invoking [onBeginTimer] — matching the EQ commit-handler clamping pattern.
 *
 * **Color discipline:** Auramite is FORBIDDEN on chip selection (`registry.C1` / `registry.O2`).
 * Selected chip uses `WarmWhiteAccent`; unselected uses `WarmWhiteAccent.copy(alpha = 0.40f)`
 * (warm-ghost coherence with the MatteBlack body).
 *
 * @param timerState    Current timer state, sourced from `PlaybackService` via the `PlaybackViewModel` facade.
 * @param onDismiss     Called on Cancel (inactive) or backdrop/back-press (any state).
 * @param onBeginTimer  Called with minutes when Begin is tapped (inactive state).
 * @param onExtendTimer Called with minutes when Extend is tapped (active state).
 * @param onCancelTimer Called when End is tapped (active state); does NOT pause playback.
 */
@Composable
internal fun ClosingVigilDialog(
    timerState: SleepTimerState,
    onDismiss: () -> Unit,
    onBeginTimer: (minutes: Int) -> Unit,
    onExtendTimer: (minutes: Int) -> Unit,
    onCancelTimer: () -> Unit,
) {
    val isActive = timerState is SleepTimerState.Active
    val voxDims = LocalVoxDimensions.current

    // When the dialog opens while a timer is already active, default to the chip matching
    // the active duration — visual continuity. Falls back to index 0 (15 min).
    val defaultPresetIndex = remember(timerState) {
        if (timerState is SleepTimerState.Active) {
            val durationMinutes = (timerState.durationMs / 60_000L).toInt()
            PRESETS.indexOfFirst { it == durationMinutes }.takeIf { it >= 0 } ?: 0
        } else {
            0
        }
    }

    // selectedPresetIndex: index into PRESETS, or CUSTOM_INDEX when a custom value is committed.
    var selectedPresetIndex by remember(timerState) { mutableIntStateOf(defaultPresetIndex) }
    var customMinutes by remember { mutableIntStateOf(0) }
    var hasCustom by remember { mutableStateOf(false) }
    var showNumpad by remember { mutableStateOf(false) }

    val customSelected = selectedPresetIndex == CUSTOM_INDEX && hasCustom

    /** Resolved minute count for the current chip selection. */
    fun resolvedMinutes(): Int = when {
        selectedPresetIndex == CUSTOM_INDEX && hasCustom -> customMinutes
        selectedPresetIndex in PRESETS.indices -> PRESETS[selectedPresetIndex]
        else -> PRESETS[0]
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier
            .auramiteBorder()
            .widthIn(max = 360.dp),
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            // Backdrop-dismiss path: explicit, even though true is Compose's default (behavior under
            // usePlatformDefaultWidth = false has varied across Compose versions; explicit
            // declaration guarantees the contract).
            dismissOnClickOutside = true,
        ),
        title = { VoxDialogTitle(stringResource(R.string.closing_vigil_dialog_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Active-state countdown header — rendered only when timer is running.
                AnimatedVisibility(visible = isActive) {
                    if (timerState is SleepTimerState.Active) {
                        // Tick engine: dialog body is otherwise static composition; 1-second LaunchedEffect
                        // drives recomputation. Self-terminates on Active -> Idle when re-keying.
                        val remaining = rememberSleepTimerRemainingMs(timerState.fireAtEpochMs)
                        Text(
                            text = stringResource(
                                R.string.closing_vigil_active_header,
                                formatTrackDuration(remaining),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = WarmWhiteAccent.copy(alpha = 0.70f),
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = voxDims.spacerXs),
                        )
                    }
                }

                // 2-column preset chip grid (3 rows × 2 cols):
                //   Row 1: 15, 30
                //   Row 2: 45, 60
                //   Row 3: 75, Custom…

                // Row 1
                Row(
                    horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    PresetChip(
                        label = PRESETS[0].toString(),
                        selected = selectedPresetIndex == 0,
                        onClick = { selectedPresetIndex = 0; hasCustom = false },
                        modifier = Modifier.weight(1f),
                    )
                    PresetChip(
                        label = PRESETS[1].toString(),
                        selected = selectedPresetIndex == 1,
                        onClick = { selectedPresetIndex = 1; hasCustom = false },
                        modifier = Modifier.weight(1f),
                    )
                }

                // Row 2
                Row(
                    horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    PresetChip(
                        label = PRESETS[2].toString(),
                        selected = selectedPresetIndex == 2,
                        onClick = { selectedPresetIndex = 2; hasCustom = false },
                        modifier = Modifier.weight(1f),
                    )
                    PresetChip(
                        label = PRESETS[3].toString(),
                        selected = selectedPresetIndex == 3,
                        onClick = { selectedPresetIndex = 3; hasCustom = false },
                        modifier = Modifier.weight(1f),
                    )
                }

                // Row 3
                Row(
                    horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    PresetChip(
                        label = PRESETS[4].toString(),
                        selected = selectedPresetIndex == 4,
                        onClick = { selectedPresetIndex = 4; hasCustom = false },
                        modifier = Modifier.weight(1f),
                    )
                    // Custom chip: label is "Custom…" until a value is committed, then "Custom: N".
                    val customLabel = if (hasCustom && customMinutes > 0) {
                        stringResource(R.string.closing_vigil_custom_filled, customMinutes)
                    } else {
                        stringResource(R.string.closing_vigil_custom_label)
                    }
                    PresetChip(
                        label = customLabel,
                        selected = customSelected,
                        onClick = { showNumpad = true },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
        confirmButton = {
            if (!isActive) {
                // Inactive — Begin starts the timer for the selected duration.
                TextButton(onClick = { onBeginTimer(resolvedMinutes()) }) {
                    Text(
                        stringResource(R.string.closing_vigil_button_begin),
                        color = WarmWhiteAccent,
                    )
                }
            } else {
                // Active — Extend adds the selected preset value to the remaining time.
                TextButton(onClick = { onExtendTimer(resolvedMinutes()) }) {
                    Text(
                        stringResource(R.string.closing_vigil_button_extend),
                        color = WarmWhiteAccent,
                    )
                }
            }
        },
        dismissButton = {
            if (!isActive) {
                // Inactive — Cancel dismisses without acting on any timer.
                TextButton(onClick = onDismiss) {
                    Text(
                        stringResource(R.string.closing_vigil_button_cancel),
                        color = DimWhite,
                    )
                }
            } else {
                // Active — End cancels the running timer WITHOUT pausing playback
                // (Premature End Must Not Affect Playback invariant).
                TextButton(onClick = onCancelTimer) {
                    Text(
                        stringResource(R.string.closing_vigil_button_end),
                        color = DimWhite,
                    )
                }
            }
        },
    )

    // Custom-duration numpad overlay — opens as a Dialog over the Closing Vigil dialog.
    // Android's window manager handles z-order natively. Closing Vigil dialog state
    // (chip selection, custom value) survives the overlay via the remember{} blocks above.
    if (showNumpad) {
        var numpadState by remember {
            mutableStateOf(NumpadState(readout = "", firstKeyPress = true))
        }
        NumpadDialogShell(
            title = stringResource(R.string.closing_vigil_numpad_title),
            onDismiss = { showNumpad = false },
        ) {
            VoxNumpad(
                initialValue = "",
                showSignToggleKey = false,  // duration is unsigned (minutes)
                showCancelKey = true,
                showOkKey = true,
                fieldMin = PlaybackService.SLEEP_TIMER_MIN_MINUTES.toFloat(),
                fieldMax = PlaybackService.SLEEP_TIMER_MAX_MINUTES.toFloat(),
                onStateChange = { numpadState = it },
                onOkPressed = {
                    // resolveCommit returns Float? — .toInt() is mandatory before coerceIn
                    // (VoxNumpad.resolveCommit contract).
                    val committed = resolveCommit(numpadState)
                        ?.toInt()
                        ?.coerceIn(
                            PlaybackService.SLEEP_TIMER_MIN_MINUTES,
                            PlaybackService.SLEEP_TIMER_MAX_MINUTES,
                        )
                    if (committed != null) {
                        customMinutes = committed
                        hasCustom = true
                        selectedPresetIndex = CUSTOM_INDEX
                    }
                    showNumpad = false
                },
                onCancelPressed = { showNumpad = false },
            )
        }
    }
}

// ---- Internal chip helpers ----

/**
 * Single preset chip for the Closing Vigil grid.
 *
 * **Color discipline:**
 * - Selected: `WarmWhiteAccent` — text/interactive-affordance token (`registry.K1` precedent).
 * - Unselected: `WarmWhiteAccent.copy(alpha = 0.40f)` — warm-ghost maintaining color-temperature
 *   coherence with selected state and MatteBlack body.
 * - Auramite FORBIDDEN here (`registry.C1` / `registry.O2` — ornament category, not interactive).
 */
@Composable
private fun PresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        modifier = modifier,
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 1,
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.18f),
            selectedLabelColor = WarmWhiteAccent,
            containerColor = MatteBlack,
            labelColor = WarmWhiteAccent.copy(alpha = 0.40f),
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = WarmWhiteAccent.copy(alpha = 0.20f),
            selectedBorderColor = WarmWhiteAccent.copy(alpha = 0.50f),
        ),
    )
}
