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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * Unified dialog title — centered, titleMedium, WarmWhiteAccent, golden lux underline.
 *
 * Layout sentinels:
 *   • Spacer between title text and lux underline = 2.dp per `registry.H5`.
 *     The underline belongs to the title, not the page below.
 *   • Title is single-line + ellipsis. Long titles soft-wrapping below the
 *     underline produces an aesthetic gap — overflow at the right edge is
 *     the canonical fallback for dialog titles.
 */
@Composable
fun VoxDialogTitle(text: String) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "+ $text +",
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(2.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.3f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.5f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        )
                    )
                )
        )
    }
}
