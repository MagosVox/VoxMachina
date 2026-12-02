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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.CommunityLinks
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Forge Connect sub-screen.
 *
 * Reached from Settings → About → "Connect with the Forge". Exposes the five community
 * channels (Website, FB Page, FB Group, Discord, Email) as compound tap rows that hand off
 * to the device's default browser / mail composer via [LocalUriHandler]. The Website row
 * leads — the Engine's front door precedes the antechambers.
 *
 * Open Hand binding (I1): this surface is reachable only by deliberate user navigation;
 * no banner, no toast, no first-launch card. Pattern-precedent: [PrivacyPolicyScreen].
 *
 * Trailing affordance icon: the web rows carry
 * [Icons.AutoMirrored.Filled.OpenInNew], the email row carries [Icons.Filled.Email]. Brand icons
 * (Facebook, Discord) are intentionally NOT used — Material Icons does not ship them,
 * brand-guideline-compliant variants would require shipping vendor vector drawables and
 * would clash with the auramite-and-void aesthetic. Generic glyphs signal the affordance
 * (external hand-off) without violating the palette.
 */
@Composable
fun ForgeConnectScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    val voxDims = LocalVoxDimensions.current

    // Reading-column end state.
    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
        ) {
            VoxScreenHeader(
                title = "CONNECT WITH THE FORGE",
                onBack = onBack,
            )

            // registry.H9: below-lux breathing room
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            Text(
                "The Fabricator-Primus welcomes the faithful who would commune with the " +
                    "Engine and shape its continued forging. Concerns, defects, petitions, " +
                    "or curiosities — all reach the Forge through the channels below.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            // Compound channel rows: label + descriptor wrapped in a single
            // tappable Column so the entire visual unit is the tap target, and the 48dp
            // Canon II.5 floor is met reliably at all font scales via
            // `minimumInteractiveComponentSize()` on the outer container.

            ForgeChannelRow(
                label = "Website",
                descriptor = "The Engine's temple on the web — the surest place to " +
                    "learn what it is, what it does, and the fidelity it keeps.",
                icon = Icons.AutoMirrored.Filled.OpenInNew,
                iconContentDescription = "Opens in browser",
                onClick = { uriHandler.openUri(CommunityLinks.WEBSITE) },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            ForgeChannelRow(
                label = "Facebook Page",
                descriptor = "Vox Machina's official Facebook page, where " +
                    "announcements and missives are sent out from time to time.",
                icon = Icons.AutoMirrored.Filled.OpenInNew,
                iconContentDescription = "Opens in browser",
                onClick = { uriHandler.openUri(CommunityLinks.FACEBOOK_PAGE) },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            ForgeChannelRow(
                label = "Facebook Group",
                descriptor = "A gathering of the Forge's faithful, where " +
                    "acolytes and magi alike can share in the mysteries of the Engine.",
                icon = Icons.AutoMirrored.Filled.OpenInNew,
                iconContentDescription = "Opens in browser",
                onClick = { uriHandler.openUri(CommunityLinks.FACEBOOK_GROUP) },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            ForgeChannelRow(
                label = "Discord Channel",
                descriptor = "Real-time communication with the Fabricator-Primus " +
                    "and the faithful.",
                icon = Icons.AutoMirrored.Filled.OpenInNew,
                iconContentDescription = "Opens in browser",
                onClick = { uriHandler.openUri(CommunityLinks.DISCORD) },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            ForgeChannelRow(
                label = "Email",
                descriptor = "Send a private petition to the Forge.",
                icon = Icons.Filled.Email,
                iconContentDescription = "Opens in mail composer",
                onClick = { uriHandler.openUri(CommunityLinks.EMAIL_FORGE) },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }
    }
}

@Composable
private fun ForgeChannelRow(
    label: String,
    descriptor: String,
    icon: ImageVector,
    iconContentDescription: String,
    onClick: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick)
            .padding(vertical = voxDims.spacerXs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            // 18.dp is a glyph-ornament sub-bucket sentinel (smaller than Material's
            // default 24.dp). Default would visually dominate the bodyLarge label; 18.dp
            // reads as a subordinate affordance hint. Justified per the registry pattern
            // for ornament-scale literals (cf. VoxScreenHeader lux underline 1.dp / 2.dp).
            Icon(
                imageVector = icon,
                contentDescription = iconContentDescription,
                tint = DimWhite,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Text(
            text = descriptor,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }
}
