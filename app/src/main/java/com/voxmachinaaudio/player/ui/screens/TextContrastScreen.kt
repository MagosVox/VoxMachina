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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlin.math.roundToInt

/**
 * The Text Contrast accessibility subpage.
 *
 * An OS-decoupled, opt-in control that lifts the always-dim read-text tiers
 * (secondary / tertiary / quaternary) toward greater legibility. Presentation
 * layer only — no color-math beyond `.copy(alpha=)`, no touch to the signal
 * path (INV-6/INV-8).
 *
 * **Control (D2):** a 5-stop stepped [Slider], commit-on-release
 * (`onValueChangeFinished`) — mirroring the stepped slider at
 * `SettingsOutputSection.kt` (local echo, snap-to-nearest in `onValueChange`,
 * commit in `onValueChangeFinished`). Endpoints "Standard" / "Maximum".
 *
 * **Exemplar (D4):** all three converted read-text tiers rendered as labelled
 * sample lines on the true dark surface — text only, no glyphs, no glow. The
 * lines read the app-wide `LocalTextContrastColors`, so committing the slider
 * relights them live (the on-device §8 witness for between-tier separation).
 *
 * **Default (D3):** stop 0 = Standard = current appearance, byte-identical
 * (INV-1); it is permitted below AA by design (artisan identity), and the
 * ladder is the opt-in remedy. Higher stops clear AA (§11 anchors).
 */
@Composable
fun TextContrastScreen(
    level: Int,
    onLevelChange: (Int) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    // The live app-wide tiers — these relight the exemplar the instant a
    // slider commit propagates through the root provider.
    val contrast = LocalTextContrastColors.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = voxDims.spacerMd),
    ) {
        VoxScreenHeader(
            title = "TEXT CONTRAST",
            onBack = onBack,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Teaching intro — itself a secondary-tier read-text line, so it lifts
        // with the setting: the page teaches by demonstrating on its own prose.
        Text(
            text = "Lift the Engine's fainter text toward greater legibility. " +
                "Standard preserves the Engine's native rendering; each step above " +
                "lifts the fainter text alone — hue is held, and the signal path is " +
                "never touched.",
            style = MaterialTheme.typography.bodyMedium,
            color = contrast.secondary,
            modifier = Modifier.padding(bottom = voxDims.spacerMd),
        )

        // ---- The control (D2) — 5-stop stepped slider, commit-on-release ----
        // Local float echo re-keyed on the committed level, so an external
        // change (e.g. Reset) re-syncs the thumb. Snap-to-nearest in
        // onValueChange keeps the thumb on a stop; the commit fires only on
        // release. steps = 3 yields 5 detents (stops - 2), per the Measured
        // Step precedent.
        var sliderValue by remember(level) { mutableStateOf(level.toFloat()) }
        val committedStop = sliderValue.roundToInt().coerceIn(0, 4)
        Slider(
            value = sliderValue,
            onValueChange = { raw -> sliderValue = raw.roundToInt().toFloat().coerceIn(0f, 4f) },
            onValueChangeFinished = { onLevelChange(sliderValue.roundToInt().coerceIn(0, 4)) },
            valueRange = 0f..4f,
            steps = 3,
            colors = SliderDefaults.colors(
                thumbColor = WarmWhiteAccent,
                activeTrackColor = WarmWhiteAccent.copy(alpha = 0.5f),
                inactiveTrackColor = DimWhite.copy(alpha = 0.2f),
            ),
            // TalkBack: announce the stop as "level N of 5" (1-indexed for the
            // ear; the ordinal is 0-based internally), anchoring the two
            // endpoints with their printed label so a screen-reader user
            // hears which end is which. §6 accessibility pin.
            modifier = Modifier.semantics {
                stateDescription = when (committedStop) {
                    0 -> "Text contrast, level 1 of 5, Standard"
                    4 -> "Text contrast, level 5 of 5, Maximum"
                    else -> "Text contrast, level ${committedStop + 1} of 5"
                }
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Standard",
                style = MaterialTheme.typography.labelSmall,
                color = contrast.secondary,
            )
            Text(
                text = "Maximum",
                style = MaterialTheme.typography.labelSmall,
                color = contrast.secondary,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // ---- The exemplar (D4) — all three tiers, labelled, text-only ----
        Text(
            text = "How it reads",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
            modifier = Modifier.padding(bottom = voxDims.spacerSm),
        )
        ExemplarLine(
            text = "Supporting text — the most common dimmed passages.",
            color = contrast.secondary,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        ExemplarLine(
            text = "Captions and sub-labels.",
            color = contrast.tertiary,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        ExemplarLine(
            text = "The faintest text — the first to be lost.",
            color = contrast.quaternary,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // ---- Reset (D5) — write stop 0; costless per INV-1 ----
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = { onLevelChange(0) })
                .minimumInteractiveComponentSize(),
        ) {
            Text(
                text = "Reset to Standard",
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Text(
                text = "Return the fainter text to the Engine's native rendering.",
                style = MaterialTheme.typography.bodySmall,
                color = contrast.tertiary,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerLg))
    }
}

/** One exemplar read-text line, rendered in the tier it demonstrates. */
@Composable
private fun ExemplarLine(
    text: String,
    color: androidx.compose.ui.graphics.Color,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
    )
}
