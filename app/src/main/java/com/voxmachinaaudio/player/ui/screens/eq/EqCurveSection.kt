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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The sticky frequency response curve
 * strip, including the "Apply EQ" overlay.
 *
 * Verbatim code-motion from `EqScreen.kt`. [showApply] is a pure derived
 * boolean computed at the call site (EqScreen) from `eqDirty`,
 * `eqVisibilityTimedOut`, `isBitPerfect`, `isSessionActive`,
 * `isReservoirStrategy`, and `auditoryCompDirty` — this composable has no
 * closure over those EqScreen locals, it only renders off the resolved flag.
 *
 * [onOpenStudio] is wired as a `clickable` on the OUTER
 * [Box], not on [FrequencyResponseCurve] directly. This is the tap arbitration:
 * the "Apply EQ" [Button] inside the [AnimatedVisibility] overlay is composed
 * AFTER (i.e. on top of) the curve within the same Box, so its own `clickable`
 * (Material3 `Button` internals) consumes the down/up gesture and the
 * consumption stops propagation to this outer `clickable` before it can fire —
 * the standard nested-clickable idiom in Compose. A tap anywhere on the strip
 * that is NOT the Button (including the transparent-gradient margin around it)
 * falls through to this outer handler and opens the Studio; a tap ON the
 * Button applies as before and never reaches [onOpenStudio].
 */
@Composable
internal fun EqCurveSection(
    bands: List<BiquadBand>,
    sampleRateHz: Int,
    mode: EqMode,
    showApply: Boolean,
    dspMutationEnabled: Boolean,
    onApplyClick: () -> Unit,
    onOpenStudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Box(modifier = modifier.fillMaxWidth().clickable(onClick = onOpenStudio)) {
        FrequencyResponseCurve(
            bands = bands,
            sampleRateHz = sampleRateHz,
            mode = mode,
            // Height is the canonical voxDims.eqCurveHeight token (registry.S3) —
            // see VoxDimensions for the per-bucket values and rationale.
            // The curve is an orientation strip, not a fidelity instrument: fidelity is
            // judged by ear, off the bit-perfect path.
            modifier = Modifier.fillMaxWidth().height(voxDims.eqCurveHeight).padding(horizontal = voxDims.spacerSm),
        )
        AnimatedVisibility(
            visible = showApply,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color(0xDD000000)),
                        )
                    )
                    // Absorb taps on the overlay's own surface (the helper text and the
                    // gradient whitespace around the Button) so a near-miss on Apply does
                    // not fall through to the outer Box's `onOpenStudio` clickable — a
                    // near-miss must do nothing, not force-rotate into the Studio
                    // No-op onClick: the Apply Button itself, composed
                    // after this Column's clickable is attached, still consumes its own
                    // gesture and fires `onApplyClick` as before.
                    .clickable(onClick = {})
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Button(
                    onClick = onApplyClick,
                    enabled = dspMutationEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2A2A2A),
                        contentColor = Color.White,
                    ),
                ) {
                    Text("Apply EQ", fontSize = 13.sp)
                }
                Text(
                    if (dspMutationEnabled) "Press to apply changes now"
                    else "Session initialising…",
                    fontSize = 10.sp,
                    color = Color(0xFFAAAAAA),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
