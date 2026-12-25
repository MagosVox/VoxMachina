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

package com.voxmachinaaudio.player.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import com.voxmachinaaudio.player.ui.components.VoxFader
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlin.math.roundToInt

/**
 * The crossfade length sliders (surface for the transition length L, 0-12 s,
 * and the skip length S, 0-3 s).
 *
 * The control is the Text Contrast stepped slider (`TextContrastScreen.kt`) with the same discipline:
 * a local float echo re-keyed on the COMMITTED value (so an external change re-syncs the thumb), snap to a
 * whole second in `onValueChange`, and the commit only on release in `onValueChangeFinished`. A drag therefore
 * never writes the store or republishes the engine's config once per detent; one gesture is one commit.
 *
 * [max] is the slider's last whole second; `steps = max - 1` yields one detent per whole second from 0 to [max].
 * Zero is "Seamless", the default and today's behaviour; any other value reads "N s".
 *
 * The crossfade sliders are offered only while Wide or Heretical is the selected policy (Settings renders them in that
 * option's own block) and are absent, not greyed, on every other policy; the stored lengths are kept. Both pass [enabled] true. The custom crossfeed sliders are always shown and pass
 * [enabled] false while Custom is not the chosen preset (or the preset rows are gated). [enabled] false greys the
 * row's own label colours and the slider (the ChannelBalance idiom in `SettingsOutputSection.kt`); no reason
 * line is drawn. [description] is a plain line under the title (normal
 * secondary contrast) saying what the row governs.
 *
 * **Also used by the notch slider, which has no zero.** [min] is the lowest detent
 * (default 0, the Passage's), [valueLabel] words the value line, the far endpoint and the screen-reader state, and
 * [startLabel] words the near endpoint; the defaults are the Passage's own.
 */
@Composable
internal fun PassageSliderRow(
    title: String,
    description: String,
    value: Int,
    max: Int,
    onCommit: (Int) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    min: Int = 0,
    valueLabel: (Int) -> String = ::passageSecondsLabel,
    startLabel: String = PASSAGE_SEAMLESS_LABEL,
) {
    val voxDims = LocalVoxDimensions.current
    val contentAlpha = if (enabled) 1f else DISABLED_ALPHA
    // Local echo re-keyed on the committed value: an external change re-syncs the thumb, and the drag moves
    // only this echo until release.
    var sliderValue by remember(value) { mutableStateOf(value.coerceIn(min, max).toFloat()) }
    val shownSeconds = sliderValue.roundToInt().coerceIn(min, max)
    val shownLabel = valueLabel(shownSeconds)

    Column(modifier = modifier.fillMaxWidth().padding(vertical = voxDims.spacerXs)) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = SoftWhite.copy(alpha = contentAlpha),
        )
        // A plain readout of what the row governs: normal secondary contrast, not under the disabled alpha.
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
        Text(
            text = shownLabel,
            style = MaterialTheme.typography.bodySmall,
            color = WarmWhiteAccent.copy(alpha = contentAlpha),
        )
        VoxFader(
            value = sliderValue,
            onValueChange = { raw ->
                sliderValue = raw.roundToInt().toFloat().coerceIn(min.toFloat(), max.toFloat())
            },
            onValueChangeFinished = { onCommit(sliderValue.roundToInt().coerceIn(min, max)) },
            valueRange = min.toFloat()..max.toFloat(),
            steps = max - min - 1,
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = title
                stateDescription = shownLabel
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = startLabel,
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite.copy(alpha = contentAlpha),
            )
            Text(
                text = valueLabel(max),
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite.copy(alpha = contentAlpha),
            )
        }
    }
}

/** The Transition Policy heading and body while a crossfade is set on Wide or Heretical (the heading is derived, not latched). */
internal const val PASSAGE_TRANSITION_LABEL = "Crossfade"

internal const val PASSAGE_TRANSITION_BODY =
    "The closing seconds of each track are blended into the opening of the next, for up to the transition length set above."

/** The same body when the sliders are hidden (a Wide session runs while another policy is selected): it points to Wide or Heretical instead of "above". */
internal const val PASSAGE_TRANSITION_BODY_UNDER_WIDE =
    "The closing seconds of each track are blended into the opening of the next, for up to the transition length set under Wide or Heretical."

/** The body while Heretical is selected and a transition length is set. */
internal const val PASSAGE_TRANSITION_BODY_HERETICAL =
    "The closing seconds of each track are blended into the opening of the next, for up to the transition length set above. Native DSD requires a brief restart. Where DSD is converted to PCM, DST and rates above DSD128 are joined without a blend."

/**
 * The clause appended to the Seamless body while a skip length is set and no transition length: on Wide (sliders shown /
 * hidden), and the first also with Heretical selected.
 */
internal const val PASSAGE_SKIP_CLAUSE = " A skip is blended into the next track for up to the skip length set above."
internal const val PASSAGE_SKIP_CLAUSE_UNDER_WIDE =
    " A skip is blended into the next track for up to the skip length set under Wide or Heretical."

/** One-line descriptions under the two row titles. */
internal const val PASSAGE_TRANSITION_DESCRIPTION = "The blend between tracks that play through to their end."
internal const val PASSAGE_SKIP_DESCRIPTION = "The blend when you press Next or Previous, or choose another track."

/** The label shared by the value line, the first endpoint and the screen-reader state at zero seconds. */
internal const val PASSAGE_SEAMLESS_LABEL = "Seamless"

/** The disabled-row alpha, the same 0.4 [PolicyOption] gives a disabled row. */
private const val DISABLED_ALPHA = 0.4f

/** "Seamless" at zero, otherwise "N s": the value line, the far endpoint and the state description. */
internal fun passageSecondsLabel(seconds: Int): String =
    if (seconds == 0) PASSAGE_SEAMLESS_LABEL else "$seconds s"

