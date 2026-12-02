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

package com.voxmachinaaudio.player.ui.theme

import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable

/**
 * The canonical Engine [androidx.compose.material3.Switch] palette — warm-white
 * thumb on a dimmed warm track when engaged, dim-white on a faint track when
 * off. Single source of truth for every toggle in the app so no call site can
 * silently fall back to raw Material3 defaults (a bright primary track / pure
 * white thumb that reads as un-themed).
 *
 * Shared by [com.voxmachinaaudio.player.ui.screens.settings.ToggleSetting] and the
 * metadata-artwork consent toggles
 * ([com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]);
 * overriding only some of the five values leaves the rest at Material defaults
 * (e.g. a pure-white thumb when engaged).
 */
@Composable
fun voxSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = WarmWhiteAccent,
    checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
    uncheckedThumbColor = DimWhite,
    uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
    uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
)
