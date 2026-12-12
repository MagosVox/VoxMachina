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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * The body-level lux underline section divider, `registry.M1.1`.
 *
 * The registry's figures, and nothing else: full bleed (`fillMaxWidth()`), 1 dp tall, a horizontal
 * gradient of [WarmWhiteAccent] from alpha 0 through a PEAK of 0.35 back to 0 (subdued: it reads as a
 * separator, not an accent). The registry's vertical spacing (`Spacer(voxDims.spacerSm)` above and
 * below) belongs to the call site - the rule itself carries none, so each host keeps its own rhythm.
 *
 * Distinct from the header lux underline (`registry.H5`: 30 % width, peak 0.50) and from the pronounced
 * heresy threshold (`registry.M1.2`: 2 dp, peak 0.85, the SOLE rule above Heretical), and from the
 * bottom bar's selected-tab hairline (`registry.M1.3`: 34 dp wide, 1 dp, peak 0.85).
 */
@Composable
internal fun LuxBodyDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(
                Brush.horizontalGradient(
                    listOf(
                        WarmWhiteAccent.copy(alpha = 0f),
                        WarmWhiteAccent.copy(alpha = 0.35f),
                        WarmWhiteAccent.copy(alpha = 0f),
                    ),
                ),
            ),
    )
}
