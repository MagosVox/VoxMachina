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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite

/**
 * Collapsible settings section header — `[chevron] [title] [optional trailing control]`.
 *
 * Tap the chevron/title area to expand/collapse; the trailing control (e.g. a Switch)
 * remains independently tappable in both states. Body content is emitted inside an
 * `AnimatedVisibility` block padded to align with the chevron offset.
 *
 * Shared by the Digital Volume Control and ReplayGain sections, the Hardware Volume
 * Control section (its outer wrapper and its nested ReplayGain sub-section both use
 * CollapsibleSection), and the Last.fm + ListenBrainz scrobble-service sections. Channel
 * Balance lives inlined inside the DVC body as ChannelBalanceSlidersBody, not as its own
 * CollapsibleSection.
 *
 * Also used by the Legal subpage for Privacy Policy and Permissions inline prose collapsibles.
 *
 * Sections with no trailing control (e.g. the Hardware Volume Control outer section)
 * pass `null` for [trailingHeaderContent] and expose their sole controls inside
 * [expandedContent].
 *
 * [interactable] is a cosmetic hint only — it greys out the chevron + title when the
 * section is not actionable (e.g. the nested DVC ReplayGain section when DVC is off,
 * which sets `interactable = sectionEnabled && digitalVolumeEnabled`). It does NOT block
 * expansion: the user can always read the description to learn why the section is
 * inert. The trailing control's own `enabled` flag governs whether it responds to
 * taps; each caller sets that independently.
 *
 * [forceExpanded] (default false) overrides the user's local expand state — when
 * true, the section is open regardless of taps. Used by callers (e.g. scrobble
 * services) that need to ensure an in-body error message remains visible when the
 * row would otherwise be collapsed. Local tap state is preserved underneath; once
 * `forceExpanded` returns to false (e.g. error cleared), the section returns to
 * the user's last-tapped expand state.
 */
@Composable
internal fun CollapsibleSection(
    title: String,
    interactable: Boolean,
    forceExpanded: Boolean = false,
    trailingHeaderContent: (@Composable () -> Unit)? = null,
    expandedContent: @Composable ColumnScope.() -> Unit,
) {
    var localExpanded by remember { mutableStateOf(false) }
    val expanded = forceExpanded || localExpanded

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable { localExpanded = !localExpanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowDown
                              else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                tint = DimWhite.copy(alpha = if (interactable) 0.7f else 0.35f),
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (interactable) SoftWhite else DimWhite.copy(alpha = 0.4f),
            )
        }
        trailingHeaderContent?.invoke()
    }
    AnimatedVisibility(visible = expanded) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 28.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
        ) {
            expandedContent()
        }
    }
}
