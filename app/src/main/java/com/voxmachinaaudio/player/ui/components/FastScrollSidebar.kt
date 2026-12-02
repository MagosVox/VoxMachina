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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import kotlinx.coroutines.launch

/**
 * A-Z fast scroll sidebar with # for numeric entries.
 * Golden radial gradient highlights the active letter during scrub.
 */
@Composable
fun FastScrollSidebar(
    letterIndexMap: Map<Char, Int>,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val letters = listOf('#') + ('A'..'Z').toList()
    var activeIndex by remember { mutableStateOf(-1) }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .width(24.dp)
            .padding(vertical = 4.dp)
            .pointerInput(letterIndexMap) {
                detectVerticalDragGestures(
                    onDragEnd = { activeIndex = -1 },
                    onDragCancel = { activeIndex = -1 },
                ) { change, _ ->
                    val yFraction = change.position.y / size.height.toFloat()
                    val idx = (yFraction * letters.size).toInt().coerceIn(0, letters.lastIndex)
                    activeIndex = idx
                    val letter = letters[idx]
                    val targetIndex = letterIndexMap[letter]
                    if (targetIndex != null) {
                        scope.launch { listState.scrollToItem(targetIndex) }
                    }
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        letters.forEachIndexed { index, letter ->
            val hasEntries = letter in letterIndexMap
            val isActive = index == activeIndex
            Text(
                text = letter.toString(),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = when {
                    isActive -> WarmWhiteAccent
                    hasEntries -> WarmWhiteAccent.copy(alpha = 0.7f)
                    else -> DimWhite.copy(alpha = 0.3f)
                },
                modifier = Modifier
                    .then(
                        if (isActive) Modifier.background(
                            Brush.radialGradient(
                                listOf(
                                    WarmWhiteAccent.copy(alpha = 0.3f),
                                    WarmWhiteAccent.copy(alpha = 0f),
                                ),
                            ),
                            RoundedCornerShape(4.dp),
                        ) else Modifier
                    )
                    .clickable(enabled = hasEntries) {
                        val targetIndex = letterIndexMap[letter] ?: return@clickable
                        scope.launch { listState.scrollToItem(targetIndex) }
                    }
                    .padding(vertical = 1.dp),
            )
        }
    }
}

/**
 * Build a letter index map from a list of display strings.
 * Non-letter first characters are bucketed under '#'.
 */
fun buildLetterIndexMap(items: List<String>): Map<Char, Int> {
    val map = mutableMapOf<Char, Int>()
    items.forEachIndexed { index, text ->
        val ch = text.firstOrNull()?.uppercaseChar() ?: return@forEachIndexed
        val letter = if (ch.isLetter()) ch else '#'
        if (letter !in map) map[letter] = index
    }
    return map
}
