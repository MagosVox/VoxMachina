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
import com.voxmachinaaudio.player.ui.components.StatusBadge
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.components.LocalLockedByCreed
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import com.voxmachinaaudio.player.ui.components.alterationForbiddenText
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.platform.LocalContext
import com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PresetDropdown(
    presets: List<EqPresetStore.EqPreset>,
    enabled: Boolean,
    activePresetName: String?,
    onLoad: (EqPresetStore.EqPreset) -> Unit,
    onSaveNew: (String) -> Unit,
    onSaveToCurrent: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onResetFlat: () -> Unit,
    onImportFile: (() -> Unit)? = null,
    onSearchAutoEq: (() -> Unit)? = null,
    onExportFile: (() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var showImportSubMenu by remember { mutableStateOf(false) }
    // Long-press context menu state
    var contextTarget by remember { mutableStateOf<String?>(null) }
    // Dialog states triggered from context menu
    var presetToDelete by remember { mutableStateOf<String?>(null) }
    var presetToRename by remember { mutableStateOf<String?>(null) }

    val voxDims = LocalVoxDimensions.current
    Box {
        Text(
            "Presets",
            style = MaterialTheme.typography.labelMedium,
            color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            // Narrow-pane safety valve: EqControlHeader's condensed row bounds this
            // trigger's max width via weight(1f, fill = false) so the GRAPHIC/PARAMETRIC
            // mode chips never concede space (they have no overflow guard and would
            // mid-word wrap). "Presets" is the flexible member of that row instead —
            // maxLines/ellipsis keep it single-line if that bound ever bites.
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // voxDims.spacerSm (horizontal) + voxDims.spacerXs (vertical) per registry.S2
            // minimumInteractiveComponentSize() restores the
            // 48dp tap-target floor per geometric.II.5 + registry.B2; the text trigger had
            // ~32-40dp effective area (text height + spacerXs verticals) below floor.
            modifier = Modifier
                .clickable(enabled = enabled) { expanded = true }
                .minimumInteractiveComponentSize()
                .padding(horizontal = voxDims.spacerSm, vertical = voxDims.spacerXs),
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false; showImportSubMenu = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorderSmall(),
        ) {
            DropdownMenuItem(
                text = { Text("Reset to flat", color = DimWhite) },
                onClick = { onResetFlat(); expanded = false },
            )
            // Save to current — overwrites the active preset
            if (activePresetName != null) {
                DropdownMenuItem(
                    text = { Text("Save to \"$activePresetName\"", color = WarmWhiteAccent) },
                    onClick = { onSaveToCurrent(activePresetName); expanded = false },
                )
            }
            DropdownMenuItem(
                text = { Text("Save new preset\u2026", color = WarmWhiteAccent) },
                onClick = { showSaveDialog = true; expanded = false },
            )
            if (onImportFile != null || onSearchAutoEq != null) {
                DropdownMenuItem(
                    text = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Import", color = DimWhite)
                            Text(
                                if (showImportSubMenu) "▲" else "▼",
                                color = DimWhite,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    },
                    onClick = { showImportSubMenu = !showImportSubMenu },
                )
                AnimatedVisibility(
                    visible = showImportSubMenu,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Column {
                        if (onImportFile != null) {
                            DropdownMenuItem(
                                text = { Text("  Import from File\u2026", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                                onClick = { onImportFile(); expanded = false; showImportSubMenu = false },
                            )
                        }
                        if (onSearchAutoEq != null) {
                            DropdownMenuItem(
                                text = { Text("  AutoEQ Profile\u2026", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                                onClick = { onSearchAutoEq(); expanded = false; showImportSubMenu = false },
                            )
                        }
                    }
                }
            }
            // Flat sibling row below the
            // Import sub-menu group. Color is WarmWhiteAccent (affirmative-
            // action convention, matches "Save to\u2026" / "Save new preset\u2026").
            // No sub-menu \u2014 only one export target per active mode.
            if (onExportFile != null) {
                DropdownMenuItem(
                    text = { Text("Export to File\u2026", color = WarmWhiteAccent) },
                    onClick = { onExportFile(); expanded = false },
                )
            }
            if (presets.isNotEmpty()) {
                presets.forEach { preset ->
                    val isActive = preset.name == activePresetName
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { onLoad(preset); expanded = false },
                                onLongClick = { contextTarget = preset.name; expanded = false },
                            )
                            // voxDims.spacerSm both axes per registry.S2
                            .padding(horizontal = voxDims.spacerSm, vertical = voxDims.spacerSm),
                    ) {
                        Text(
                            preset.name,
                            color = if (isActive) WarmWhiteAccent else SoftWhite,
                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Long-press context menu — Rename / Delete
        DropdownMenu(
            expanded = contextTarget != null,
            onDismissRequest = { contextTarget = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorderSmall(),
        ) {
            DropdownMenuItem(
                text = { Text("Rename", color = SoftWhite) },
                onClick = { presetToRename = contextTarget; contextTarget = null },
            )
            DropdownMenuItem(
                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                onClick = { presetToDelete = contextTarget; contextTarget = null },
            )
        }
    }

    if (showSaveDialog) {
        SavePresetDialog(
            onConfirm = { name -> onSaveNew(name); showSaveDialog = false },
            onDismiss = { showSaveDialog = false },
        )
    }
    presetToDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { presetToDelete = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Delete Preset") },
            text = { Text("Purge \"$name\" from the presets?", color = DimWhite) },
            confirmButton = {
                TextButton(onClick = { onDelete(name); presetToDelete = null }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { presetToDelete = null }) { Text("Cancel", color = DimWhite) }
            },
        )
    }
    presetToRename?.let { oldName ->
        RenamePresetDialog(
            currentName = oldName,
            onConfirm = { newName -> onRename(oldName, newName); presetToRename = null },
            onDismiss = { presetToRename = null },
        )
    }
}

/**
 * Search dialog for AutoEQ bundled profiles.
 * Shows results after 2+ characters are typed. Max 50 results.
 * Tapping a result invokes [onProfileSelected] and closes the dialog.
 */
@Composable
internal fun AutoEqSearchDialog(
    onProfileSelected: (AutoEqIndex.Entry) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<AutoEqIndex.Entry>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(query) {
        if (query.length >= 2) {
            isLoading = true
            searchError = null
            try {
                val hits = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    AutoEqIndex.search(context, query)
                }
                results = hits.take(50)
            } catch (e: Exception) {
                // A cancelled search/load is not a failure; rethrow so structured concurrency sees it.
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.w("EqDialogs", "AutoEQ search failed", e)
                results = emptyList()
                searchError = "The AutoEQ profiles could not be searched."
            } finally {
                isLoading = false
            }
        } else {
            results = emptyList()
            searchError = null
            isLoading = false
        }
    }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(150)
        focusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("AutoEQ Profile") },
        text = {
            val voxDims = LocalVoxDimensions.current
            Column {
                TextField(
                    modifier = Modifier
                        .focusRequester(focusRequester)
                        .fillMaxWidth(),
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            "Enter headphone or IEM name\u2026",
                            color = LocalTextContrastColors.current.quaternary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = SoftWhite, unfocusedTextColor = SoftWhite,
                        cursorColor = WarmWhiteAccent,
                        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = WarmWhiteAccent, unfocusedIndicatorColor = DimWhite.copy(alpha = 0.3f),
                    ),
                )
                // voxDims.spacerSm per registry.S2
                Spacer(modifier = Modifier.height(voxDims.spacerSm))
                when {
                    searchError != null -> {
                        Text(
                            searchError!!,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = voxDims.spacerSm),
                        )
                    }
                    isLoading -> {
                        // Box height is loading-state visual container \u2014 voxDims.spacerLg \u00d7 2 approximates
                        // the 80.dp legibility floor for a centered progress indicator.
                        // spacerLg is 20/28/36dp C/R/L \u2192 2\u00d7 = 40/56/72dp. Compact slightly under 80dp;
                        // accepted as legible for a centered spinner.
                        Box(modifier = Modifier.fillMaxWidth().height(voxDims.spacerLg + voxDims.spacerLg), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = WarmWhiteAccent, strokeWidth = 2.dp)
                        }
                    }
                    query.length >= 2 && results.isEmpty() -> {
                        Text(
                            "Nothing answers this search.",
                            color = LocalTextContrastColors.current.secondary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = voxDims.spacerSm),
                        )
                    }
                    else -> {
                        LazyColumn(modifier = Modifier.fillMaxWidth()) {
                            items(results) { entry ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onProfileSelected(entry); onDismiss() }
                                        .padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        entry.name,
                                        color = SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        entry.source,
                                        color = LocalTextContrastColors.current.secondary,
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = DimWhite) }
        },
    )
}

@Composable
internal fun RenamePresetDialog(currentName: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var tfv by remember {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(
            text = currentName,
            selection = androidx.compose.ui.text.TextRange(0, currentName.length),
        ))
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); focusRequester.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Rename Preset") },
        text = {
            TextField(
                modifier = Modifier.focusRequester(focusRequester),
                value = tfv, onValueChange = { tfv = it }, singleLine = true,
                colors = TextFieldDefaults.colors(
                    focusedTextColor = SoftWhite, unfocusedTextColor = SoftWhite,
                    cursorColor = WarmWhiteAccent,
                    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = WarmWhiteAccent, unfocusedIndicatorColor = DimWhite.copy(alpha = 0.3f),
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { if (tfv.text.isNotBlank()) onConfirm(tfv.text.trim()) },
                enabled = tfv.text.isNotBlank() && tfv.text.trim() != currentName,
            ) { Text("Rename", color = if (tfv.text.isNotBlank() && tfv.text.trim() != currentName) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = DimWhite) }
        },
    )
}

// Numeric-entry dialogs (Gain / Frequency / Q / Headroom / Closing Vigil Custom Duration):
//   • Five callsites (four EQ + one Closing Vigil) share the same dialog shell
//     (NumpadDialogShell below).
//   • Positioned in the middle of the top half of the screen so the band row
//     being edited remains visible below the dialog.
//   • No title row and no footer OK/Cancel buttons — OK lives inside
//     the numpad grid (showOkKey = true). Tap-outside / back-press = cancel.
//   • Compressed: numpadKeyGap = 0 (keys stick together) per VoxDimensions.
//
// Hardware-keyboard interception is preserved on the dialog's content
// modifier so Tab/Enter/Direction keys cannot bypass the in-grid OK key.

/**
 * Shared shell for the four numeric-entry dialogs.
 *
 * Renders a Dialog positioned in the upper region of the screen with an
 * auramite border and MatteBlack fill, a [VoxDialogTitle] header (centered
 * "+ title +" with golden lux underline) and a numpad slot. Tap-outside /
 * back-press dismisses via [onDismiss]; commit-on-OK and Cancel are wired
 * by the caller's `onOkPressed` and `onCancelPressed` on the embedded
 * VoxNumpad. There is no AlertDialog footer — the grid contains both keys.
 *
 * @param title    Header text. Parametric band edits pass `"Band X"`;
 *                 graphic-band gain edits pass the band's frequency label
 *                 (e.g., `"1 kHz"`); standalone surfaces pass `"Headroom"`
 *                 / `"Preamp"`.
 */
@Composable
internal fun NumpadDialogShell(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val dims = LocalVoxDimensions.current
    val reduceMotion = rememberReduceMotion()
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val screenHeightDp = LocalConfiguration.current.screenHeightDp

    // Width: key-grid side + outer padding × 2, clamped to leave the canonical
    // side margin (`voxDims.numpadDialogSideMargin`) on both edges.
    //
    // `LocalConfiguration` (window-relative) is used here rather than the pane-scoped
    // dimension:
    //   1. `dialogTopPad` below is deliberately window-relative geometry (the
    //      modal centers in the window frame, not the pane).
    //   2. This width clamp cannot bind in any window wide enough to host two
    //      panes (≥ ~681dp) — the clamp only ever engages well below that.
    //   3. In the mixed regime, the pane bucket (Large) and the window bucket
    //      (XLarge/XXLarge) resolve to IDENTICAL dimension rows, so window-scoped
    //      and pane-scoped reads are equivalent today.
    // FRAGILITY: if XLarge/XXLarge ever step up from Large-identity, this site
    // must be re-anchored window-scoped (or explicitly pane-scoped) — the
    // equivalence in (3) is the only thing keeping this correct.
    val keyGridWidth = dims.numpadKeySize * 4 + dims.numpadKeyGap * 3
    val dialogWidth = (keyGridWidth + dims.numpadOuterPadding * 2)
        .coerceAtMost((screenWidthDp.dp - dims.numpadDialogSideMargin * 2))

    // Vertical position: dialog top edge sits at `numpadDialogTopFraction` of
    // screen height so the dialog still hugs the upper region (band row
    // visible below) but leaves room for the title + lux underline.
    val dialogTopPad = (screenHeightDp * dims.numpadDialogTopFraction).dp

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(dims.numpadReadoutGap),
                modifier = Modifier
                    .padding(top = dialogTopPad)
                    .width(dialogWidth)
                    .background(MatteBlack, RoundedCornerShape(8.dp))
                    .auramiteBorder()
                    .onPreviewKeyEvent { event ->
                        // Hardware-keyboard interception: consume Tab /
                        // Enter / Direction / Spacebar so they cannot bypass
                        // the numpad interaction grammar.
                        event.key in setOf(
                            Key.Tab, Key.Enter, Key.NumPadEnter,
                            Key.DirectionUp, Key.DirectionDown,
                            Key.DirectionLeft, Key.DirectionRight,
                            Key.Spacebar,
                        )
                    }
                    .padding(dims.numpadOuterPadding),
            ) {
                // Title row: "+ title +" centered, WarmWhiteAccent, golden lux underline.
                VoxDialogTitle(title)
                CompositionLocalProvider(LocalReduceMotion provides reduceMotion) {
                    content()
                }
            }
        }
    }
}

@Composable
internal fun GainEntryDialog(
    currentGain: Float,
    title: String,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialText = String.format("%.1f", currentGain)
    var numpadState by remember { mutableStateOf(NumpadState(readout = initialText, firstKeyPress = true)) }
    NumpadDialogShell(title = title, onDismiss = onDismiss) {
        VoxNumpad(
            initialValue = initialText,
            showSignToggleKey = true,
            showCancelKey = true,
            showOkKey = true,
            fieldMin = -12f,
            fieldMax = 12f,
            onStateChange = { numpadState = it },
            onOkPressed = {
                val commit = resolveCommit(numpadState)
                if (commit != null) onConfirm(commit.coerceIn(-12f, 12f)) else onDismiss()
            },
            onCancelPressed = onDismiss,
        )
    }
}

@Composable
internal fun FrequencyEntryDialog(
    currentFreq: Float,
    title: String,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialText = String.format("%.0f", currentFreq)
    var numpadState by remember { mutableStateOf(NumpadState(readout = initialText, firstKeyPress = true)) }
    NumpadDialogShell(title = title, onDismiss = onDismiss) {
        VoxNumpad(
            initialValue = initialText,
            showSignToggleKey = false,  // frequency is unsigned (20–20000 Hz)
            showCancelKey = true,
            showOkKey = true,
            fieldMin = 20f,
            fieldMax = 20000f,
            onStateChange = { numpadState = it },
            onOkPressed = {
                val commit = resolveCommit(numpadState)
                if (commit != null) onConfirm(commit.coerceIn(20f, 20000f)) else onDismiss()
            },
            onCancelPressed = onDismiss,
        )
    }
}

@Composable
internal fun QEntryDialog(
    currentQ: Float,
    title: String,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialText = String.format("%.2f", currentQ)
    var numpadState by remember { mutableStateOf(NumpadState(readout = initialText, firstKeyPress = true)) }
    NumpadDialogShell(title = title, onDismiss = onDismiss) {
        VoxNumpad(
            initialValue = initialText,
            showSignToggleKey = false,  // Q is unsigned (0.1–10)
            showCancelKey = true,
            showOkKey = true,
            fieldMin = 0.1f,
            fieldMax = 10f,
            onStateChange = { numpadState = it },
            onOkPressed = {
                val commit = resolveCommit(numpadState)
                if (commit != null) onConfirm(commit.coerceIn(0.1f, 10f)) else onDismiss()
            },
            onCancelPressed = onDismiss,
        )
    }
}

@Composable
internal fun HeadroomEntryDialog(
    currentHeadroom: Float,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialText = String.format("%.1f", currentHeadroom)
    var numpadState by remember { mutableStateOf(NumpadState(readout = initialText, firstKeyPress = true)) }
    NumpadDialogShell(title = "Headroom", onDismiss = onDismiss) {
        VoxNumpad(
            initialValue = initialText,
            showSignToggleKey = true,
            showCancelKey = true,
            showOkKey = true,
            fieldMin = -12f,
            fieldMax = 0f,
            onStateChange = { numpadState = it },
            onOkPressed = {
                val commit = resolveCommit(numpadState)
                // Positive entry clamps silently to 0f.
                if (commit != null) onConfirm(commit.coerceIn(-12f, 0f)) else onDismiss()
            },
            onCancelPressed = onDismiss,
        )
    }
}

@Composable
internal fun SavePresetDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Save Preset") },
        text = {
            TextField(
                value = name, onValueChange = { name = it },
                placeholder = { Text("Preset name", color = LocalTextContrastColors.current.tertiary) },
                singleLine = true,
                colors = TextFieldDefaults.colors(
                    focusedTextColor = SoftWhite, unfocusedTextColor = SoftWhite,
                    cursorColor = WarmWhiteAccent,
                    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = WarmWhiteAccent, unfocusedIndicatorColor = DimWhite.copy(alpha = 0.3f),
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { if (name.isNotBlank()) onConfirm(name.trim()) },
                enabled = name.isNotBlank()) {
                Text("Save", color = if (name.isNotBlank()) WarmWhiteAccent else DimWhite)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = DimWhite) } },
    )
}

/**
 * Status strip — capsule badges showing active EQ state.
 * Replaces the static "Enabling EQ processes DSD files as PCM" text.
 * Badges shown only when relevant.
 */
@Composable
internal fun EqStatusStrip(
    enabled: Boolean,
    preampDb: Float,
    userHeadroomDb: Float,
    isBitPerfect: Boolean,
    modifier: Modifier = Modifier,
) {
    val badges = mutableListOf<Pair<String, Color>>()

    if (isBitPerfect) {
        // The lock base is shared by Bit Perfect and the DSD Modulated creed; the badge names the one
        // that is actually holding the chain.
        val lockLabel = if (LocalLockedByCreed.current) ModulatedDsdCopy.LOCK_BADGE else "BIT PERFECT"
        badges.add(lockLabel to WarmWhiteAccent.copy(alpha = 0.5f))
    } else if (enabled) {
        badges.add("DSP ACTIVE" to WarmWhiteAccent)
    } else {
        badges.add("EQ OFF" to DimWhite.copy(alpha = 0.4f))
    }

    if (kotlin.math.abs(preampDb) >= 0.05f) {
        badges.add("PRE ${formatGain(preampDb)}" to WarmWhiteAccent)
    }
    if (kotlin.math.abs(userHeadroomDb) >= 0.05f) {
        badges.add("HDR ${formatGain(userHeadroomDb)}" to WarmWhiteAccent)
    }

    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            // spacerXs per registry.S2; badge inter-spacing is bucket-aware (6/8/10dp C/R/L).
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            badges.forEach { (label, color) ->
                StatusBadge(label, color)
            }
        }
        // Float domain warning — visible only when EQ is active (earns its space)
        if (enabled && !isBitPerfect) {
            Text(
                text = "Signal enters float32 domain · integer bypass, DSD native, and DoP unavailable",
                style = MaterialTheme.typography.labelSmall,
                color = LocalTextContrastColors.current.tertiary,
                modifier = Modifier.padding(top = 4.dp),
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * Collapsible gain staging section — first item in the LazyColumn.
 * Shows headroom slider and read-only computed gain readout.
 * Greyed out when transport doesn't support gain staging (DSD Native, DoP, Integer).
 */
@Composable
internal fun GainStagingSection(
    preampDb: Float,
    userHeadroomDb: Float,
    enabled: Boolean,
    isBitPerfect: Boolean,
    bands: List<BiquadBand>,
    onHeadroomChanged: (Float) -> Unit,
    auditoryCompEnabled: Boolean = false,
    auditoryCompReferenceLevelDb: Float = 75f,
    onAuditoryCompEnabledChanged: (Boolean) -> Unit = {},
    onAuditoryCompReferenceLevelChanged: (Float) -> Unit = {},
    /**
     * False during session adoption — gates headroom slider interaction and the
     * AuditoryComp switch. Separate from [isBitPerfect] (which uses its own
     * custom-alpha lockout). Two distinct disable sources, two distinct expressions.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val view = LocalView.current

    // Compute auto-attenuation from band peaks (mirrors EqProcessor logic)
    val peakGainDb = bands.filter { it.enabled && !it.type.ignoresGain }.maxOfOrNull { it.gainDb.coerceAtLeast(0f) } ?: 0f
    val autoAttenuationDb = if (peakGainDb > 0f) -peakGainDb else 0f
    val effectivePreGainDb = preampDb + userHeadroomDb + autoAttenuationDb

    // Active when either EQ or Auditory Comp is processing
    val isActive = (enabled || auditoryCompEnabled) && !isBitPerfect

    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isActive) 1f else 0.35f)
            .padding(vertical = voxDims.spacerXs),
    ) {
        // Header — label+chevron centered, gain value anchored right. Tap to expand/collapse.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = voxDims.spacerXs),
        ) {
            // Centered: label + chevron (always visually centered regardless of gain text)
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "GAIN STAGING ${if (expanded) "\u25B2" else "\u25BC"}",
                    style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 2.sp),
                    color = SoftWhite,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Box(modifier = Modifier
                    .fillMaxWidth(0.25f)
                    .height(1.dp)
                    .background(Brush.horizontalGradient(listOf(
                        WarmWhiteAccent.copy(alpha = 0f),
                        WarmWhiteAccent.copy(alpha = 0.3f),
                        WarmWhiteAccent.copy(alpha = 0f),
                    ))))
            }
            // Right-anchored: effective gain (collapsed only)
            if (!expanded) {
                Text(
                    "${formatGain(effectivePreGainDb)} dB",
                    style = MaterialTheme.typography.labelSmall,
                    color = DimWhite,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 4.dp),
                )
            }
        }

        // Expanded content — smooth vertical reveal
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
          Column {
            if (!isActive) {
                Text(
                    "Inactive on current transport",
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalTextContrastColors.current.secondary,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }

            // Headroom slider
            var isDragging by remember { mutableStateOf(false) }
            var dragHeadroom by remember { mutableFloatStateOf(userHeadroomDb) }
            val displayHeadroom = if (isDragging) dragHeadroom else userHeadroomDb
            var showHeadroomEntry by remember { mutableStateOf(false) }

            Row(
                // voxDims.spacerXs for vertical row padding per registry.S2
                modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Headroom",
                    style = MaterialTheme.typography.bodyMedium,
                    color = SoftWhite,
                    // eqBandLabelWidth equivalent — fixed-width label column. On Compact
                    // "Headroom" (8 chars) at bodyMedium is ~68dp at base scale — 80.dp
                    // provides comfortable clearance. Kept as sentinel.
                    modifier = Modifier.width(80.dp),
                )

                // Headroom: left = -12 dB (max attenuation), right = 0 dB (off)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(32.dp)
                        .padding(horizontal = 8.dp)
                        // I-ADOPTION-GATED: block drag during session adoption (separate
                        // from isActive BP/session guard — two distinct disable sources).
                        .then(if (isActive && dspMutationEnabled) Modifier.pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    isDragging = true
                                    val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                    dragHeadroom = ((frac * 12f) - 12f).coerceIn(-12f, 0f)
                                    onHeadroomChanged(dragHeadroom)
                                },
                                onDragEnd = {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onHeadroomChanged(dragHeadroom)
                                    isDragging = false
                                },
                                onDragCancel = { isDragging = false },
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                                    dragHeadroom = ((frac * 12f) - 12f).coerceIn(-12f, 0f)
                                    onHeadroomChanged(dragHeadroom)
                                },
                            )
                        } else Modifier)
                        .then(if (isActive && dspMutationEnabled) Modifier.pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                onHeadroomChanged(((frac * 12f) - 12f).coerceIn(-12f, 0f))
                            }
                        } else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    // Track
                    Box(
                        modifier = Modifier.fillMaxWidth().height(4.dp)
                            .background(DimWhite.copy(alpha = 0.20f), RoundedCornerShape(2.dp))
                    )
                    // Fill — from left edge to thumb position
                    val thumbFrac = ((displayHeadroom + 12f) / 12f).coerceIn(0f, 1f)
                    Canvas(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                        drawRect(
                            color = WarmWhiteAccent,
                            topLeft = Offset(0f, 0f),
                            size = androidx.compose.ui.geometry.Size(thumbFrac * size.width, size.height),
                        )
                    }
                    // Thumb
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            color = WarmWhiteAccent,
                            radius = 6.dp.toPx(),
                            center = Offset(thumbFrac * size.width, size.height / 2f),
                        )
                    }
                }

                Text(
                    text = "${formatGain(displayHeadroom)} dB",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (kotlin.math.abs(displayHeadroom) >= 0.05f) WarmWhiteAccent else DimWhite,
                    // 64.dp — fixed-width readout column. "+−12.0 dB" is ~62dp at bodyMedium
                    // base scale. Sentinel.
                    modifier = Modifier.width(64.dp)
                        // I-ADOPTION-GATED: tap-to-type headroom entry also blocked during adoption.
                        .then(if (isActive && dspMutationEnabled) Modifier.clickable { showHeadroomEntry = true } else Modifier),
                    textAlign = TextAlign.End,
                )
            }

            if (showHeadroomEntry) {
                HeadroomEntryDialog(
                    currentHeadroom = userHeadroomDb,
                    onConfirm = { value -> onHeadroomChanged(value); showHeadroomEntry = false },
                    onDismiss = { showHeadroomEntry = false },
                )
            }

            // voxDims.spacerSm per registry.S2
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // Header row — label + enable switch
            var showAuditoryCompForbidden by remember { mutableStateOf(false) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Auditory Compensation",
                    style = MaterialTheme.typography.labelMedium,
                    color = DimWhite,
                )
                Spacer(modifier = Modifier.weight(1f))
                Switch(
                    checked = auditoryCompEnabled && !isBitPerfect,
                    onCheckedChange = {
                        if (isBitPerfect) {
                            showAuditoryCompForbidden = true
                        } else {
                            onAuditoryCompEnabledChanged(it)
                        }
                    },
                    // I-ADOPTION-GATED: disable during session adoption.
                    // BP lockout stays on its checked=x&&!isBitPerfect path; two distinct
                    // disable sources, two distinct expressions (spec §6 BP correctness).
                    enabled = dspMutationEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = WarmWhiteAccent,
                        checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                        uncheckedThumbColor = if (isBitPerfect) DimWhite.copy(alpha = 0.4f) else DimWhite,
                        uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                        uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                    ),
                )
            }

            if (showAuditoryCompForbidden) {
                AlertDialog(
                    onDismissRequest = { showAuditoryCompForbidden = false },
                    containerColor = MatteBlack,
                    modifier = Modifier.auramiteBorder(),
                    title = { VoxDialogTitle("Alteration Forbidden") },
                    text = {
                        Text(
                            alterationForbiddenText(LocalLockedByCreed.current, firstOnly = true),
                            color = DimWhite,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { showAuditoryCompForbidden = false }) {
                            Text("OK", color = WarmWhiteAccent)
                        }
                    },
                )
            }

            // Reference Level slider — visible only when auditory comp is enabled
            val auditoryCompActive = auditoryCompEnabled && !isBitPerfect
            AnimatedVisibility(
                visible = auditoryCompActive,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    // Reference Level slider
                    var isDraggingRef by remember { mutableStateOf(false) }
                    var dragRefLevel by remember { mutableFloatStateOf(auditoryCompReferenceLevelDb) }
                    val displayRefLevel = if (isDraggingRef) dragRefLevel else auditoryCompReferenceLevelDb

                    Row(
                        // voxDims.spacerXs for vertical row padding per registry.S2
                        modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerXs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Reference Level",
                            style = MaterialTheme.typography.bodyMedium,
                            color = SoftWhite,
                            // 110.dp — "Reference Level" (15 chars) at bodyMedium is ~108dp at base
                            // scale. Sentinel.
                            modifier = Modifier.width(110.dp),
                        )

                        // Range: 50f (left) to 90f (right)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(32.dp)
                                .padding(horizontal = 8.dp)
                                // I-ADOPTION-GATED: block drag/tap during session adoption.
                                // Two separate disable sources (adoption vs BP/session); expressed
                                // separately per spec §6 BP-correctness requirement.
                                .then(if (dspMutationEnabled) Modifier
                                    .pointerInput(Unit) {
                                        detectHorizontalDragGestures(
                                            onDragStart = { offset ->
                                                isDraggingRef = true
                                                val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                                dragRefLevel = (50f + frac * 40f).coerceIn(50f, 90f)
                                                onAuditoryCompReferenceLevelChanged(dragRefLevel)
                                            },
                                            onDragEnd = {
                                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                                onAuditoryCompReferenceLevelChanged(dragRefLevel)
                                                isDraggingRef = false
                                            },
                                            onDragCancel = { isDraggingRef = false },
                                            onHorizontalDrag = { change, _ ->
                                                change.consume()
                                                val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                                                dragRefLevel = (50f + frac * 40f).coerceIn(50f, 90f)
                                                onAuditoryCompReferenceLevelChanged(dragRefLevel)
                                            },
                                        )
                                    }
                                    .pointerInput(Unit) {
                                        detectTapGestures { offset ->
                                            val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                            onAuditoryCompReferenceLevelChanged((50f + frac * 40f).coerceIn(50f, 90f))
                                        }
                                    }
                                else Modifier),
                            contentAlignment = Alignment.Center,
                        ) {
                            // Track
                            Box(
                                modifier = Modifier.fillMaxWidth().height(4.dp)
                                    .background(DimWhite.copy(alpha = 0.20f), RoundedCornerShape(2.dp))
                            )
                            // Fill — from left edge to thumb position
                            val thumbFrac = ((displayRefLevel - 50f) / 40f).coerceIn(0f, 1f)
                            Canvas(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                                drawRect(
                                    color = WarmWhiteAccent,
                                    topLeft = Offset(0f, 0f),
                                    size = androidx.compose.ui.geometry.Size(thumbFrac * size.width, size.height),
                                )
                            }
                            // Thumb
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                drawCircle(
                                    color = WarmWhiteAccent,
                                    radius = 6.dp.toPx(),
                                    center = Offset(thumbFrac * size.width, size.height / 2f),
                                )
                            }
                        }

                        Text(
                            text = "${"%.0f".format(displayRefLevel)} dB",
                            style = MaterialTheme.typography.bodyMedium,
                            color = WarmWhiteAccent,
                            // 64.dp — same readout-column sentinel as Headroom row above.
                            modifier = Modifier.width(64.dp),
                            textAlign = TextAlign.End,
                        )
                    }

                    // Computed gains readout
                    val lowGain = (80f - displayRefLevel).coerceAtLeast(0f) * 0.22f
                    val highGain = (80f - displayRefLevel).coerceAtLeast(0f) * 0.12f
                    Text(
                        "Low shelf: +${"%.1f".format(lowGain)} dB at 120 Hz",
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.tertiary,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    Text(
                        "High shelf: +${"%.1f".format(highGain)} dB at 8 kHz",
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.tertiary,
                        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                    )
                }
            }

            // Read-only gain readout
            // 4.dp spacers above/below readout section — sub-bucket sentinels (fine-grained
            // visual breathing within the expanded section; bucket scaling would create
            // unwanted asymmetry with adjacent slider tracks).
            Spacer(modifier = Modifier.height(4.dp))
            GainReadoutLine("Preamp", preampDb)
            GainReadoutLine("Headroom", displayHeadroom)
            GainReadoutLine("Auto EQ attenuation", autoAttenuationDb)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp)
                    .height(1.dp)
                    .background(DimWhite.copy(alpha = 0.1f))
            )
            GainReadoutLine("Effective pre-gain", effectivePreGainDb, highlight = true)
            Spacer(modifier = Modifier.height(4.dp))
          }
        }
    }
}

@Composable
internal fun GainReadoutLine(
    label: String,
    valueDb: Float,
    highlight: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = SoftWhite.copy(alpha = 0.7f),
            modifier = Modifier.weight(1f),
        )
        Text(
            "${formatGain(valueDb)} dB",
            style = MaterialTheme.typography.labelSmall,
            color = if (highlight) WarmWhiteAccent else SoftWhite.copy(alpha = 0.7f),
        )
    }
}
