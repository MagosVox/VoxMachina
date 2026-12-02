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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.CommunityLinks
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Legal subpage. One interposed page reached via Settings → ABOUT → Legal ›, holding
 * Licenses, Privacy Policy and Permissions.
 *
 * - Licenses and Attributions ›: leaf tap-out to the existing [LicensesScreen]
 *   (long page with internal collapsibles; nesting collapsibles is forbidden UX).
 * - Privacy Policy ▾: inline [CollapsibleSection] rendering [PrivacyPolicyBody].
 * - Permissions ▾: inline [CollapsibleSection] rendering [PermissionsBody].
 *
 * Prose composables are single-sourced with the standalone [PrivacyPolicyScreen] and
 * [PermissionsScreen].
 */
@Composable
fun LegalScreen(
    onLicensesTap: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val uriHandler = LocalUriHandler.current

    // Reading-column end state.
    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.spacerMd),
        ) {
            VoxScreenHeader(
                title = "LEGAL",
                onBack = onBack,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            // (1) Licenses and Attributions ›  — leaf tap-out
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onLicensesTap)
                    .minimumInteractiveComponentSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Licenses and Attributions",
                        style = MaterialTheme.typography.bodyLarge,
                        color = WarmWhiteAccent,
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = DimWhite.copy(alpha = 0.7f),
                    modifier = Modifier.size(20.dp),
                )
            }

            // (2) Privacy Policy ▾  — inline collapsible
            CollapsibleSection(
                title = "Privacy Policy",
                interactable = true,
            ) {
                PrivacyPolicyBody()
            }

            // (3) Permissions ▾  — inline collapsible
            CollapsibleSection(
                title = "Permissions",
                interactable = true,
            ) {
                PermissionsBody()
            }

            // (4) Legal contact — petition channel for licence / attribution / takedown /
            // statutory matters. Distinct from the Privacy Policy's contact row (privacy@)
            // and the Forge Connect screen's channel row (forge@): each surface routes to its own
            // inbox so incoming mail is pre-sorted by the surface the listener tapped.
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            Text(
                "Contact",
                style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            Text(
                CommunityLinks.EMAIL_LEGAL_ADDRESS,
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable { uriHandler.openUri(CommunityLinks.EMAIL_LEGAL) },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }
    }
}
