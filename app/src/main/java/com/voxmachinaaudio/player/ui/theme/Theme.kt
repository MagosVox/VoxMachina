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

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

/**
 * Vox Machina theme — forced dark mode, luxury palette.
 *
 * No system theme override. No dynamic color. No light theme.
 * Non-negotiable.
 *
 * Font scale is NOT pinned here. The Engine's font-scale pin (`registry.L8`) lives at
 * `MainActivity.attachBaseContext`, where the Activity's `Configuration.fontScale`
 * is overridden to 1.0 for every window it opens — a theme-root `LocalDensity`
 * provider does not reach a Compose `Dialog`'s own window, so the
 * theme carries none.
 */
private val VoxDarkColorScheme = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    tertiary = DarkTertiary,
    onTertiary = DarkOnTertiary,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    error = DarkError,
    onError = DarkOnError,
)

@Composable
fun VoxMachinaSecundusTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = VoxDarkColorScheme,
        typography = VoxTypography,
        content = content,
    )
}
