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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * EqScreen's condensed control header.
 *
 * Presets | mode toggle | ON/OFF switch row, plus the band-count picker / AutoEQ profile label
 * row directly beneath it. All mutation logic stays hoisted at the call site
 * (EqScreen); this composable only assembles the existing [PresetDropdown],
 * [VoxChip], [Switch], and band-count [VoxChip] row.
 */
@Composable
internal fun EqControlHeader(
    presets: List<EqPresetStore.EqPreset>,
    mode: EqMode,
    dspMutationEnabled: Boolean,
    activePresetName: String?,
    onLoad: (EqPresetStore.EqPreset) -> Unit,
    onSaveNew: (String) -> Unit,
    onSaveToCurrent: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onResetFlat: () -> Unit,
    onImportFile: () -> Unit,
    onSearchAutoEq: () -> Unit,
    onExportFile: () -> Unit,
    onModeGraphicClick: () -> Unit,
    onModeParametricClick: () -> Unit,
    enabled: Boolean,
    isBitPerfect: Boolean,
    onEnabledCheckedChange: (Boolean) -> Unit,
    autoEqProfile: AutoEqIndex.Entry?,
    onAutoEqInfoTap: () -> Unit,
    activeCounts: List<Int>,
    bandCount: Int,
    onBandCountSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val view = LocalView.current

    androidx.compose.foundation.layout.Column(modifier = modifier) {
        // ---- Condensed header: Presets | Mode toggle | ON/OFF switch ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Presets-row vertical padding is spacerXs (6dp Compact), reclaiming vertical
                // across the nav→presets and presets→band gaps as part
                // of the EQ/DSP compaction.
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
            // SpaceBetween yields the even split two flanking weight(1f)
            // Spacers would produce (gap = (rowWidth - childrenWidth) / 2 either
            // side of the mode-chip Row) while leaving the chip Row free to declare
            // its own weight below — see the comment there for why that matters at
            // narrow widths.
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left: Preset dropdown.
            // Narrow-pane minimum gap so the Switch can never overlap the chips:
            // `weight(1f, fill = false)` bounds this trigger to whatever width the
            // (fixed-size) mode chips + Switch leave behind, so IT concedes space
            // under pressure instead of the chips. The chips deliberately get no
            // such bound — their VoxChip labels have no overflow guard, so
            // shrinking them mid-word-wraps ("PARAMETRI"/"C"); "Presets" carries a
            // maxLines/ellipsis guard instead (EqDialogs.kt PresetDropdown) and is
            // short enough that this is a no-op at every comfortable pane width.
            // Large-bucket panes (410-599dp) step horizontalPadding/spacerSm up in
            // an otherwise-narrow column, which is what pushes the row's total
            // width past the pane at ~414dp.
            Box(modifier = Modifier.weight(1f, fill = false)) {
                PresetDropdown(
                    presets = presets.filter { it.mode == mode },
                    enabled = dspMutationEnabled,
                    activePresetName = activePresetName,
                    onLoad = onLoad,
                    onSaveNew = onSaveNew,
                    onSaveToCurrent = onSaveToCurrent,
                    onDelete = onDelete,
                    onRename = onRename,
                    onResetFlat = onResetFlat,
                    onImportFile = onImportFile,
                    onSearchAutoEq = onSearchAutoEq,
                    onExportFile = onExportFile,
                )
            }

            // Center: GRAPHIC / PARAMETRIC mode chips — always measured at natural
            // (unweighted, unbounded) width; see the PresetDropdown comment above
            // for why the flex burden lives there instead. softWrap = false here is
            // a defense-in-depth guard: if this Row is ever squeezed, the labels
            // overflow rather than mid-word-wrap.
            Row(horizontalArrangement = Arrangement.Center) {
                VoxChip(
                    selected = mode == EqMode.GRAPHIC,
                    onClick = onModeGraphicClick,
                    label = {
                        Text(
                            "GRAPHIC",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                    // I-ADOPTION-GATED: no prior BP enabled-param; adoption gate only.
                    enabled = dspMutationEnabled,
                )
                Spacer(modifier = Modifier.width(4.dp))
                VoxChip(
                    selected = mode == EqMode.PARAMETRIC,
                    onClick = onModeParametricClick,
                    label = {
                        Text(
                            "PARAMETRIC",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                    // I-ADOPTION-GATED: no prior BP enabled-param; adoption gate only.
                    enabled = dspMutationEnabled,
                )
            }

            // Right: ON/OFF switch
            Switch(
                checked = enabled && !isBitPerfect,
                onCheckedChange = {
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    onEnabledCheckedChange(it)
                },
                // I-ADOPTION-GATED: disable during session adoption.
                // BP stays on its checked=x&&!isBitPerfect path; two distinct disable sources.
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

        // ---- Band count picker / AutoEQ profile label ----
        // When an AutoEQ profile is active the count picker is replaced by the profile
        // name + source label and a (i) button. All band controls are also locked (see below).
        val countPickerNestedScroll = remember {
            object : NestedScrollConnection {
                // onPostScroll: consume leftover horizontal after the LazyRow has scrolled,
                // so the parent HorizontalPager cannot steal the gesture. Must NOT use
                // onPreScroll here — that would consume the delta before the LazyRow sees it,
                // preventing the LazyRow from scrolling at all.
                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    return if (available.x != 0f) Offset(available.x, 0f)
                    else Offset.Zero
                }
            }
        }
        if (autoEqProfile != null) {
            val entry = autoEqProfile
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = 2.dp),
            ) {
                Text(
                    "${entry.name} · ${entry.source}",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.Center)
                        .padding(horizontal = 48.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                IconButton(
                    onClick = onAutoEqInfoTap,
                    modifier = Modifier.align(Alignment.CenterEnd),
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = "AutoEQ profile info",
                        tint = DimWhite.copy(alpha = 0.6f),
                    )
                }
            }
        } else {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = 2.dp)
                    .nestedScroll(countPickerNestedScroll),
                horizontalArrangement = if (mode == EqMode.GRAPHIC) Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally) else Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(activeCounts) { count ->
                    VoxChip(
                        selected = bandCount == count,
                        onClick = { onBandCountSelected(count) },
                        label = { Text("$count", style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")) },
                        // I-ADOPTION-GATED: no prior BP enabled-param; adoption gate only.
                        enabled = dspMutationEnabled,
                    )
                }
            }
        }
    }
}
