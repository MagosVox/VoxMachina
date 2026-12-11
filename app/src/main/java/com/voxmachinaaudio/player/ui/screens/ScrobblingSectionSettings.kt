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

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.scrobble.ScrobblingSettingsState
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Scrobbling service settings section — Last.fm + ListenBrainz auth
 * and enable/disable toggles.
 *
 * Stateless: all state and callbacks come from the caller.
 *
 * Structured as two
 * [CollapsibleSection] rows (Last.fm + ListenBrainz), each with an
 * authenticated-state row sharing the [AuthenticatedRow] private composable.
 * Matches the DVC-family [CollapsibleSection] precedent.
 */
@Composable
fun ScrobblingSectionSettings(
    state: ScrobblingSettingsState,
    onLastFmConnectClick: () -> Unit,
    onLastFmSignOut: () -> Unit,
    onLastFmToggle: (Boolean) -> Unit,
    onListenBrainzValidate: (String) -> Unit,
    onListenBrainzSignOut: () -> Unit,
    onListenBrainzToggle: (Boolean) -> Unit,
    lastFmError: String? = null,
    listenBrainzError: String?,
) {
    val voxDims = LocalVoxDimensions.current
    var showLastFmSignOutDialog by remember { mutableStateOf(false) }
    var showLbSignOutDialog by remember { mutableStateOf(false) }
    var lbTokenInput by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxWidth()) {

        // ---- Last.fm ----
        // forceExpanded: when an error is set, keep the row open so the error is
        // visible regardless of the user's tap state. Returns to user-tap state
        // once the error clears (next Connect tap or successful auth).
        CollapsibleSection(
            title = "Last.fm",
            interactable = true,
            forceExpanded = lastFmError != null,
            trailingHeaderContent = null,
        ) {
            if (!state.lastFm.authenticated) {
                // Unauthenticated: Connect pill
                FilterChip(
                    selected = false,
                    onClick = onLastFmConnectClick,
                    label = {
                        Text(
                            "Connect Last.fm",
                            style = MaterialTheme.typography.bodySmall,
                            color = WarmWhiteAccent,
                        )
                    },
                )
                if (lastFmError != null) {
                    ErrorRow(message = lastFmError)
                }
            } else {
                // Authenticated: status pill + sign-out pill + toggle
                AuthenticatedRow(
                    username = state.lastFm.username,
                    enabled = state.lastFm.enabled,
                    onSignOut = { showLastFmSignOutDialog = true },
                    onToggle = onLastFmToggle,
                )
            }
        }

        Spacer(Modifier.height(voxDims.spacerSm))

        // ---- ListenBrainz ----
        // forceExpanded: same posture as Last.fm — error keeps row open.
        CollapsibleSection(
            title = "ListenBrainz",
            interactable = true,
            forceExpanded = listenBrainzError != null,
            trailingHeaderContent = null,
        ) {
            if (!state.listenBrainz.authenticated) {
                // Unauthenticated: token field + Validate pill on the same row.
                // Validate becomes a column rather than a stranded button below the field —
                // keeps the action visually paired with its input.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = lbTokenInput,
                        onValueChange = { lbTokenInput = it },
                        label = {
                            Text(
                                "User token",
                                color = DimWhite,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (lbTokenInput.isNotBlank()) {
                                    onListenBrainzValidate(lbTokenInput.trim())
                                }
                            },
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = SoftWhite,
                            unfocusedTextColor = SoftWhite,
                            cursorColor = WarmWhiteAccent,
                            focusedBorderColor = WarmWhiteAccent,
                            unfocusedBorderColor = DimWhite.copy(alpha = 0.3f),
                            focusedLabelColor = WarmWhiteAccent,
                            unfocusedLabelColor = DimWhite,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(voxDims.spacerSm))
                    val canValidate = lbTokenInput.isNotBlank()
                    FilterChip(
                        selected = false,
                        onClick = {
                            if (canValidate) onListenBrainzValidate(lbTokenInput.trim())
                        },
                        enabled = canValidate,
                        label = {
                            Text(
                                "Validate",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (canValidate) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
                            )
                        },
                    )
                }
                if (listenBrainzError != null) {
                    ErrorRow(message = listenBrainzError)
                }
            } else {
                // Authenticated: status pill + sign-out pill + toggle
                AuthenticatedRow(
                    username = state.listenBrainz.username,
                    enabled = state.listenBrainz.enabled,
                    onSignOut = { showLbSignOutDialog = true },
                    onToggle = onListenBrainzToggle,
                )
            }
        }
    }

    // ---- Sign-out confirmation dialogs ----

    if (showLastFmSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showLastFmSignOutDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Sign Out of Last.fm") },
            text = {
                Text(
                    "Disconnect Last.fm scrobbling? You can reconnect at any time.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onLastFmSignOut()
                    showLastFmSignOutDialog = false
                }) {
                    Text("Sign Out", color = WarmWhiteAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showLastFmSignOutDialog = false }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }

    if (showLbSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showLbSignOutDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Sign Out of ListenBrainz") },
            text = {
                Text(
                    "Disconnect ListenBrainz scrobbling? You can reconnect at any time.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onListenBrainzSignOut()
                    showLbSignOutDialog = false
                }) {
                    Text("Sign Out", color = WarmWhiteAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showLbSignOutDialog = false }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }
}

/**
 * Authenticated service row: `[Scrobbling as <username> pill]` `[Sign Out pill]` `[Switch]`.
 *
 * The username pill uses `weight(1f)` and `basicMarquee` for long usernames —
 * matches `registry.T2b` track-title idiom and `registry.H4 Tier 2` long-title fallback.
 * Spacers use `voxDims.spacerSm` — no hardcoded dp.
 *
 * Shared between Last.fm and ListenBrainz authenticated-state rows — the deduplication
 * win of the restructure.
 */
@Composable
private fun AuthenticatedRow(
    username: String?,
    enabled: Boolean,
    onSignOut: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = false,
            onClick = {},
            enabled = false, // status pill — not actionable
            label = {
                Text(
                    "Scrobbling as ${username ?: "unknown"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = WarmWhiteAccent,
                    maxLines = 1,
                    modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                )
            },
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(voxDims.spacerSm))
        FilterChip(
            selected = false,
            onClick = onSignOut,
            label = {
                Text(
                    "Sign Out",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            },
        )
        Spacer(Modifier.width(voxDims.spacerSm))
        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = WarmWhiteAccent,
                checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                uncheckedThumbColor = DimWhite,
                uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
            ),
        )
    }
}

/**
 * Unified error row for both scrobble services — `[warning glyph] [error message]`.
 *
 * Shared between Last.fm and ListenBrainz error sub-rows so error treatment is
 * consistent. Renders:
 * - `voxDims.spacerSm` above for breathing room from the affordance row
 * - `Icons.Outlined.WarningAmber` glyph + text in `WarningAmber` per `registry.C`
 *   semantic warning category — replaces the prior `MaterialTheme.colorScheme.error`
 *   which is too garish on the Vox dark palette
 * - `basicMarquee(iterations = Int.MAX_VALUE)` on the message Text — matches
 *   `registry.L1` row-overflow strategy + `registry.H4 Tier 2` long-text fallback
 * - `padding(start = voxDims.spacerSm)` to align the glyph with the FilterChip
 *   inset; matches the same token as inter-element spacing in `AuthenticatedRow`
 *
 * Does NOT depend on row expand state — the caller (`CollapsibleSection` with
 * `forceExpanded = error != null`) keeps the section open while the error is set,
 * so this row is always reachable when relevant.
 */
@Composable
private fun ErrorRow(message: String) {
    val voxDims = LocalVoxDimensions.current
    Spacer(Modifier.height(voxDims.spacerSm))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.WarningAmber,
            contentDescription = null, // decorative — message Text is the semantic label
            tint = WarningAmber,
            // Uses voxDims.glyphSm (not a hardcoded 16.dp sentinel) so this glyph
            // scales with screen class like every other bucketed glyph in
            // this file, matching the ServerStatusRow parity KDoc
            // (ui/screens/ServersSectionSettings.kt).
            modifier = Modifier.size(voxDims.glyphSm),
        )
        Spacer(Modifier.width(voxDims.spacerSm))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = WarningAmber,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .basicMarquee(iterations = Int.MAX_VALUE),
        )
    }
}
