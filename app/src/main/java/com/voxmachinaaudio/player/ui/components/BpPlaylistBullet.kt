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

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit

/**
 * Canonical bullet glyph for DAC laurels (§III Hardware Annal) and Listener Laurels (§V).
 *
 * Renders U+25C8 (◈ White Diamond Containing Black Small Diamond) in the given [color].
 * The glyph unifies the laurel
 * bullet with the bit-perfect-capable indicator (`PlaylistListScreen.kt:849`),
 * giving Sanctum + future BP-Playlist surfaces one visual signature.
 *
 * The glyph is class-colored per laurel: gold for lineage one-shots, warm white for
 * fidelity/service laurels, blue for tier laurels, and a cooler cautionary tone for
 * Storm-Touched-class laurels. In the Sanctum surface those tones resolve from the
 * `Laurel*` token family (achievement/ranking semantic space) per registry.C1 — call
 * sites pass a fully-resolved [Color] by value, so this component is token-agnostic.
 * Keeping the bullet as a separate Composable (rather than inline text) allows
 * Listener Laurel rendering to consume the same component without duplication.
 *
 * No blink behavior — laurels are permanent earned states; static color is the full signal.
 *
 * [fontSize] defaults to [MaterialTheme.typography.bodyMedium.fontSize] so the bullet
 * tracks its sibling text at all font-scale values. Pass an explicit value only when the
 * call site needs the bullet to size independently of the body scale.
 *
 * This is the canonical declaration of the BP Playlist bullet; the future BP
 * Playlist surface will inherit it from this component.
 */
@Composable
public fun BpPlaylistBullet(
    color: Color,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = MaterialTheme.typography.bodyMedium.fontSize,
) {
    Text(
        // U+25C8 White Diamond Containing Black Small Diamond — canonical
        // bit-perfect-capable glyph (PlaylistListScreen.kt:849). Laurel bullets adopt the
        // diamond too so the visual signature is unified across Sanctum + future BP-Playlist surfaces.
        text = "◈",
        color = color,
        fontSize = fontSize,
        fontWeight = FontWeight.Bold,
        modifier = modifier,
    )
}
