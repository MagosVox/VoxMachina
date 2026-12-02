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

package com.voxmachinaaudio.player.ui.verse

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/** Test tags of the verse's controls. */
internal const val TAG_TOGGLE = "verse-toggle"
internal const val TAG_SWAP = "verse-swap"

/**
 * The verse control: one [VerseTuning.TOGGLE_GLYPH_DP] glyph in the default 48dp `IconButton` (no `.size()`; the
 * `registry.B2` floor), toggled in place. Hidden: the app's off-but-present level
 * (`SoftWhite` at 0.35, as Shuffle/Repeat off); shown: lit `WarmWhiteAccent` (the screen's
 * lit-when-on grammar). Plain navigation voice: never "verse".
 *
 * The glyph is the outlined lyric glyph (never a chevron in the zone where
 * the controls were - the collapse chevron lives there).
 */
@Composable
internal fun VerseToggle(
    shown: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The harness's comparison glyph sits behind the structural gate: a release reads VerseTuning only.
    val prior = VerseDebugConfig.HARNESS && LocalVerseHarnessOptions.current?.glyphScale == VerseGlyphScale.PRIOR
    val glyphDp = if (prior) VerseHarnessComparisons.PRIOR_TOGGLE_GLYPH_DP else VerseTuning.TOGGLE_GLYPH_DP
    IconButton(onClick = onClick, modifier = modifier.testTag(TAG_TOGGLE)) {
        Icon(
            imageVector = Icons.Outlined.Lyrics,
            contentDescription = if (shown) "Hide lyrics" else "Show lyrics",
            tint = if (shown) WarmWhiteAccent else SoftWhite.copy(alpha = VerseTuning.CONTROL_OFF_ALPHA),
            modifier = Modifier.size(glyphDp.dp),
        )
    }
}

/**
 * The source swap and its readout: a [VerseTuning.SWAP_GLYPH_DP] circular-arrows glyph over **both
 * source names stacked, the active one lit**. The whole stack is the control
 * ([VerseTuning.CONTROL_TOUCH_DP] wide, the full band tall, so the `registry.B2` floor holds on
 * every cell); the readout is inside the control
 * and nowhere else (confinement rule).
 */
@Composable
internal fun VerseSwap(
    primaryName: String,
    alternateName: String,
    alternateShown: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shownName = if (alternateShown) alternateName else primaryName
    val prior = VerseDebugConfig.HARNESS && LocalVerseHarnessOptions.current?.glyphScale == VerseGlyphScale.PRIOR
    val glyphDp = if (prior) VerseHarnessComparisons.PRIOR_SWAP_GLYPH_DP else VerseTuning.SWAP_GLYPH_DP
    val nameSp = if (prior) VerseHarnessComparisons.PRIOR_SWAP_NAME_SP else VerseTuning.SWAP_NAME_SP
    Column(
        modifier = modifier
            .testTag(TAG_SWAP)
            .width(VerseTuning.CONTROL_TOUCH_DP.dp)
            .fillMaxHeight()
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "Switch lyrics source"
                stateDescription = "Showing $shownName"
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Sync,
            contentDescription = null,
            tint = SoftWhite.copy(alpha = VerseTuning.SWAP_GLYPH_ALPHA),
            modifier = Modifier.size(glyphDp.dp),
        )
        SourceName(primaryName, lit = !alternateShown, sizeSp = nameSp)
        SourceName(alternateName, lit = alternateShown, sizeSp = nameSp)
    }
}

/**
 * One source name, centred under the glyph. The text box is the full control width, so it shares the glyph's horizontal
 * centre (the column's [VerseTuning.CONTROL_TOUCH_DP] / 2 axis), and `letterSpacing` is zeroed:
 * `labelSmall`'s 0.5sp tracking trails the last glyph and shifts the visible letters off centre.
 * The size is [VerseTuning.SWAP_NAME_SP] and the line height is the font's own: `labelSmall`'s
 * fixed 16sp line would hold every name at 16dp however small the type.
 */
@Composable
private fun SourceName(name: String, lit: Boolean, sizeSp: Float) {
    Text(
        text = name,
        modifier = Modifier.width(VerseTuning.CONTROL_TOUCH_DP.dp),
        style = MaterialTheme.typography.labelSmall.copy(
            fontSize = sizeSp.sp,
            lineHeight = TextUnit.Unspecified,
            letterSpacing = 0.sp,
        ),
        color = if (lit) WarmWhiteAccent else SoftWhite.copy(alpha = VerseTuning.CONTROL_OFF_ALPHA),
        textAlign = TextAlign.Center,
    )
}

/**
 * Harness-only stand-ins for a light or busy ambient substrate (the
 * 0.58 scrim over pure white, saturated yellow and a busy cover). The real ambient layer is the
 * app's own and is chosen in the overflow menu; these are what it cannot be forced to be.
 * Reads the harness options from the CompositionLocal and **composes nothing when there are
 * none** (always, in production), so `NowPlayingScreen` calls it with no argument. The stand-ins
 * themselves stand behind [VerseDebugConfig.DEBUG_HOOKS]: the host test drives them on a
 * debug build without the harness; a release build folds the gate and ships none of them.
 */
@Composable
internal fun VerseSubstrateLayer(modifier: Modifier = Modifier) {
    if (!VerseDebugConfig.DEBUG_HOOKS) return
    val substrate = LocalVerseHarnessOptions.current?.substrate ?: return
    when (substrate) {
        VerseSubstrate.AMBIENT -> Unit
        VerseSubstrate.NEAR_WHITE -> Box(modifier.fillMaxSize().background(Color(0xFFFFFFFF)))
        VerseSubstrate.SATURATED_YELLOW -> Box(modifier.fillMaxSize().background(Color(0xFFFFE600)))
        VerseSubstrate.BUSY -> Canvas(modifier.fillMaxSize()) {
            val palette = listOf(
                Color(0xFFFFFFFF), Color(0xFFE53935), Color(0xFFFFEB3B), Color(0xFF1E88E5),
                Color(0xFF111111), Color(0xFF43A047), Color(0xFFF5F5F5), Color(0xFFFB8C00),
            )
            val bar = 22.dp.toPx()
            var x = 0f
            var i = 0
            while (x < size.width) {
                drawRect(palette[i % palette.size], topLeft = Offset(x, 0f), size = Size(bar, size.height))
                x += bar
                i++
            }
            var y = 0f
            var j = 0
            while (y < size.height) {
                drawRect(palette[(j * 3 + 1) % palette.size].copy(alpha = 0.55f), topLeft = Offset(0f, y), size = Size(size.width, bar * 0.6f))
                y += bar * 1.4f
                j++
            }
        }
    }
}
