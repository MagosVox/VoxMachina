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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite

/**
 * The EQ band list (`LazyColumn` item
 * content), a `LazyListScope` extension so the extraction preserves the exact
 * composition order/keys of `EqScreen`'s original `itemsIndexed` block
 * (verbatim code-motion; the AutoEQ-locked read-only row, [GraphicBandRow]
 * branch, and [ParametricBandCard] branch are unchanged).
 *
 * No per-card Parametric delete affordance (no trash `IconButton` beside a band card):
 * portrait has no
 * per-card delete, and landscape must match. The desk-foot "− Remove Band /
 * + Add Band" controls are the sole band add/remove affordance in both
 * orientations. Every call site (portrait and landscape alike)
 * composes the plain [ParametricBandCard] branch below.
 */
internal fun LazyListScope.eqBandListContent(
    bands: List<BiquadBand>,
    mode: EqMode,
    isAutoEqLocked: Boolean,
    isBitPerfect: Boolean,
    dspMutationEnabled: Boolean,
    bandListState: LazyListState,
    onGraphicGainChanged: (index: Int, newGain: Float) -> Unit,
    onGraphicCommit: () -> Unit,
    onParametricBandChanged: (index: Int, newBand: BiquadBand) -> Unit,
    onParametricCommit: () -> Unit,
    /**
     * Threaded to
     * every [GraphicBandRow] / [ParametricBandCard] in this list so the
     * caller can maintain a live in-flight-drag count and disable the
     * desk-foot Add/Remove affordance while any drag is active anywhere in
     * the list. Defaulted `null`; the portrait call site passes nothing
     */
    onDragActiveChanged: ((Boolean) -> Unit)? = null,
) {
    // ---- Band list ----
    // The per-band controls
    // (graphic gain bars, parametric Switch / VoxChip / sliders)
    // honor the universal "no DSP under BP except DVC" rule via the
    // `enabled = !isBitPerfect` gate. The master enable AlertDialog
    // already fires on BP entry; this gate makes the sub-controls
    // mechanically inert as well.
    itemsIndexed(bands, key = { index, _ -> index }) { index, band ->
        if (isAutoEqLocked) {
            // AutoEQ locked — compact read-only row: frequency + gain only, no sliders
            Row(
                modifier = androidx.compose.ui.Modifier
                    .fillMaxWidth()
                    .padding(vertical = 5.dp, horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${formatFreqInput(band.frequency)} Hz",
                    color = LocalTextContrastColors.current.secondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                // Role-gated, excluded from Text Contrast per INV-3 — the dim
                // half of this ternary encodes negative/cut gain, not a plain
                // read-text dim; converting would collapse the gain-sign color
                // distinction (the interaction/role-state
                // exclusion class, INV-3(ii) — NOT the
                // decorative-border class, which names a different
                // site, AuguryDisclosureCard.kt's `.border(color=…)`).
                Text(
                    "${formatGain(band.gainDb)} dB",
                    color = if (band.gainDb >= 0f) SoftWhite.copy(alpha = 0.85f) else DimWhite.copy(alpha = 0.65f),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                )
            }
        } else if (mode == EqMode.GRAPHIC) {
            GraphicBandRow(
                band = band,
                // I-ADOPTION-GATED: AND adoption gate with BP gate.
                enabled = !isBitPerfect && dspMutationEnabled,
                onGainChanged = { newGain -> onGraphicGainChanged(index, newGain) },
                onCommit = onGraphicCommit,
                // Cancels an in-flight drag at the source on a
                // structural mutation (band list size change).
                structuralKey = bands.size,
                onDragActiveChanged = onDragActiveChanged,
            )
        } else {
            // Both orientations compose the plain ParametricBandCard (no per-card delete).
            // The desk-foot Remove/Add Band controls are the sole band-count
            // mutation surface in both orientations.
            ParametricBandCard(
                index = index,
                band = band,
                // I-ADOPTION-GATED: AND adoption gate with BP gate.
                enabled = !isBitPerfect && dspMutationEnabled,
                onBandChanged = { newBand -> onParametricBandChanged(index, newBand) },
                bandListState = bandListState,
                onCommit = onParametricCommit,
                // Uniform guard across both orientations, even
                // though portrait's only band-count mutation path (count-picker
                // chips) already gates on a confirm dialog.
                structuralKey = bands.size,
                onDragActiveChanged = onDragActiveChanged,
            )
        }
    }
}
