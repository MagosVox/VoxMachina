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

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.audio.scrobble.ScrobblingSettingsState
import com.voxmachinaaudio.player.ui.screens.ScrobblingSectionSettings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * SCROBBLING section body: the wrapper closes the section with the standard rule.
 */
@Composable
internal fun SettingsScrobblingSection(
    scrobblingState: ScrobblingSettingsState,
    onLastFmConnectClick: () -> Unit,
    onLastFmSignOut: () -> Unit,
    onLastFmToggle: (Boolean) -> Unit,
    onListenBrainzValidate: (String) -> Unit,
    onListenBrainzSignOut: () -> Unit,
    onListenBrainzToggle: (Boolean) -> Unit,
    lastFmError: String?,
    listenBrainzError: String?,
) {
    val voxDims = LocalVoxDimensions.current

    SectionHeader("SCROBBLING")

    ScrobblingSectionSettings(
        state = scrobblingState,
        onLastFmConnectClick = onLastFmConnectClick,
        onLastFmSignOut = onLastFmSignOut,
        onLastFmToggle = onLastFmToggle,
        onListenBrainzValidate = onListenBrainzValidate,
        onListenBrainzSignOut = onListenBrainzSignOut,
        onListenBrainzToggle = onListenBrainzToggle,
        lastFmError = lastFmError,
        listenBrainzError = listenBrainzError,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}
