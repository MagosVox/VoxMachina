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

package com.voxmachinaaudio.player.ui.screens.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.network.discovery.ScanStatus
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkServerRow
import com.voxmachinaaudio.player.network.library.ServerAvailability
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.NetworkSourceIndicator
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Streaming sub-tab content for the Library screen.
 *
 * Renders:
 * - **Top row:** scan status label + "Scan" button (disabled while [ScanStatus.Scanning]).
 * - **Failure banner:** visible only when [scanStatus] is [ScanStatus.Failed].
 *   Shows [SCAN_FAILED_GLASS_COPY] — a legible sentence, never the raw exception
 *   reason. The raw [ScanStatus.Failed.reason] is preserved on the type for
 *   diagnostics surfaces (AdvancedDiagnostics SSDP section) only.
 * - **Server list:** one row per [NetworkServerRow], tappable to browse, rendered
 *   in a `LazyColumn` (`Modifier.weight(1f)` in the host `Column`) — a declared
 *   overflow strategy applying Geometric Canon registry.L1's discipline to
 *   VERTICAL list cardinality (registry.L1 itself scopes to HORIZONTAL
 *   sibling-width overflow — `Row`/`LazyRow`/`FlowRow` —
 *   `Doctrine/ui_canonical_registry.md` `:558`; the vertical entry is
 *   registry.L7 (`ui_canonical_registry.md:611`).
 *   Cardinality is not discovery-bounded, see below. Enrolled native-tongue servers
 *   render alongside SSDP-discovered DLNA servers in this SAME list — friendlyName +
 *   a minimal lane [MarkerPill] tag ONLY when [NetworkServerRow.dualMouthAmbiguous]
 *   (a DLNA row and an enrolled row sharing one friendly name), and dimmed +
 *   non-interactive when [ServerAvailability.ENROLLED_UNREACHABLE].
 * - **Empty state:** persistent — always visible when [networkSources] is empty,
 *   forked on scan state: while
 *   [ScanStatus.Scanning] a light "Searching for servers…" placeholder occupies the
 *   list area; the settled "Nothing on your network has answered." message with its teaching
 *   subtext is reserved for the post-scan states ([ScanStatus.Idle] /
 *   [ScanStatus.Failed]) — a first-run scan never claims absence while still looking.
 *
 * **Invariant:** this composable is ALWAYS shown when the Streaming sub-tab is
 * active — never conditionally hidden. The empty state is a first-class UX element.
 *
 * @param networkSources Live list of discovered DLNA servers + enrolled native-tongue
 *   servers ([NetworkServerRow]; DLNA-only callers with zero enrollments see only DLNA rows).
 * @param scanStatus Current scan lifecycle state.
 * @param onScanTap Called when the user taps the Scan button.
 * @param onSourceTap Called when the user taps a server row to browse its content.
 * @param modifier Modifier for the root column.
 */
@Composable
internal fun StreamingLibraryContent(
    networkSources: List<NetworkServerRow>,
    scanStatus: ScanStatus,
    onScanTap: () -> Unit,
    onSourceTap: (LibrarySource) -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = voxDims.horizontalPadding,
                    end = voxDims.horizontalPadding,
                    top = voxDims.spacerSm,
                    bottom = voxDims.spacerXs,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val statusLabel = when (scanStatus) {
                is ScanStatus.Scanning -> "Searching…"
                is ScanStatus.Idle -> when {
                    scanStatus.lastScanAt == null -> "Tap Scan to discover servers"
                    networkSources.isEmpty() -> "No servers found"
                    networkSources.size == 1 -> "1 server discovered"
                    else -> "${networkSources.size} servers discovered"
                }
                is ScanStatus.Failed -> "Scan failed"
            }
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(voxDims.spacerSm))
            Button(
                onClick = onScanTap,
                enabled = scanStatus !is ScanStatus.Scanning,
                colors = ButtonDefaults.buttonColors(
                    containerColor = WarmWhiteAccent.copy(alpha = 0.12f),
                    contentColor = WarmWhiteAccent,
                    disabledContainerColor = WarmWhiteAccent.copy(alpha = 0.04f),
                    disabledContentColor = DimWhite.copy(alpha = 0.4f),
                ),
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Scan for network servers",
                    modifier = Modifier.size(voxDims.glyphSm),
                )
                Spacer(modifier = Modifier.width(voxDims.spacerXs))
                Text("Scan", style = MaterialTheme.typography.labelMedium)
            }
        }

        if (scanStatus is ScanStatus.Failed) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = DimWhite.copy(alpha = 0.7f),
                    modifier = Modifier.size(voxDims.glyphSm),
                )
                Spacer(modifier = Modifier.width(voxDims.spacerSm))
                // Glass shows the legible sentence; the raw exception reason stays on
                // ScanStatus.Failed.reason for diagnostics surfaces only (no raw exception
                // text on a first-run library surface).
                Text(
                    text = SCAN_FAILED_GLASS_COPY,
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = 0.7f),
                )
            }
        }

        HorizontalDivider(
            color = WarmWhiteAccent.copy(alpha = 0.08f),
            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
        )

        if (networkSources.isEmpty()) {
            // Always-rendered empty state — not an absence. Forked THREE ways:
            // a scan in flight must not
            // claim absence, and neither may the never-scanned cold state —
            // Idle(lastScanAt = null) is what renders during the structural async
            // gap between the session acquire and the Scanning write (worker wake →
            // multicast-lock acquire → status write), which is every first-ever tap.
            // Only a SETTLED state (a completed or failed scan) may say "none found."
            if (scanStatus is ScanStatus.Scanning ||
                (scanStatus is ScanStatus.Idle && scanStatus.lastScanAt == null)
            ) {
                // Light in-progress placeholder — the status row already carries
                // "Searching…"; this echoes it in the list area so the empty body
                // never reads as a settled result mid-scan.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerLg),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Searching for servers…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalTextContrastColors.current.tertiary,
                    )
                }
            } else {
                // Settled-empty (post-scan Idle / Failed): honest absence + teaching
                // subtext in plain language (acronyms follow the plain words, never
                // lead the first-run line).
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerLg),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Cloud,
                        contentDescription = null,
                        tint = DimWhite.copy(alpha = 0.3f),
                        modifier = Modifier.size(voxDims.glyphLg),
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    Text(
                        text = "Nothing on your network has answered.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalTextContrastColors.current.secondary,
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerXs))
                    Text(
                        text = "Tap Scan to search your local network for machines that share music, such as a home media server.",
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.quaternary,
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerXs))
                    // Scan is SSDP discovery, which
                    // structurally cannot find Subsonic servers (no SSDP
                    // advertisement). Without this line, a listener with only
                    // a Subsonic server sees a dead end that keeps pointing
                    // at the one button that will never find it.
                    Text(
                        text = "Servers that speak Subsonic are enrolled in Settings, under Servers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.quaternary,
                    )
                }
            }
        } else {
            // LazyColumn with weight(1f) in the host Column — a declared overflow
            // strategy applying Geometric Canon registry.L1's discipline to VERTICAL
            // list cardinality. registry.L1 itself scopes to HORIZONTAL sibling-width
            // overflow only (Row/LazyRow/FlowRow, ui_canonical_registry.md:558) —
            // registry.L7 (ui_canonical_registry.md:611) names vertical cardinality. SSDP-discovered DLNA
            // rows AND enrolled Subsonic/Jellyfin/Plex
            // rows share this ONE list — cardinality is not bounded by LAN
            // discovery alone, so the list must scroll rather than assume it fits.
            // No per-row divider — local library
            // lists draw none, so network rows draw none. (The section divider above
            // the list area stays — it is a header separator, not row rhythm.)
            LazyColumn(modifier = Modifier.weight(1f)) {
                // Crash-safety assumption (LazyColumn needs unique keys): enrolled serverId
                // = Room @PrimaryKey UUID minted at enroll (ServerEnrollmentEntity.kt:124 /
                // ServerEnrollmentFacade.kt serverIdFactory); DLNA serverId = SSDP UDN, deduped
                // by NetworkDiscoveryManager before reaching this list — disjoint by construction,
                // not type; a duplicate key throws.
                items(networkSources, key = { row -> row.source.serverId }) { row ->
                    StreamingServerRow(
                        row = row,
                        onClick = { onSourceTap(row.source) },
                    )
                }
                item { Spacer(modifier = Modifier.height(voxDims.spacerXs)) }
            }
        }
    }
}

/**
 * Legible failure-banner copy for the Streaming sub-tab.
 *
 * Shown on glass whenever [ScanStatus.Failed] is current, in place of the raw
 * [ScanStatus.Failed.reason] (exception text belongs to diagnostics surfaces —
 * the AdvancedDiagnostics SSDP section renders the raw reason). One sentence of
 * state, one of recourse; plain teaching register.
 */
internal const val SCAN_FAILED_GLASS_COPY =
    "The scan could not complete. Confirm this device is connected to your local network, then scan again."

/**
 * Single server row in the Streaming sub-tab.
 *
 * Displays [LibrarySource.friendlyName]. Each
 * row is independently tappable, EXCEPT [ServerAvailability.ENROLLED_UNREACHABLE]
 * rows: those render dimmed
 * per the shipped disabled idiom (`DimWhite.copy(alpha = 0.3f)`, `registry.M2`
 * companion convention — see `ui_canonical_registry.md` "Disabled state") and are
 * non-interactive, present-but-marked-unavailable rather than absent (the
 * row itself is never pruned, only its tap affordance withdrawn while unreachable).
 * A [MarkerPill] lane tag ("SUBSONIC" etc.) renders ONLY when
 * [NetworkServerRow.dualMouthAmbiguous].
 *
 * Touch-target floor: 48dp via `heightIn(min = 48.dp)` per Geometric Canon II.5
 * (visual padding alone falls short at font-scale 1.0+) — held even when disabled,
 * so the tappable Row itself never drops below the 48dp floor regardless of
 * availability. The enclosing Column may still grow taller on unreachable rows,
 * which carry a secondary recourse line beneath the Row.
 */
@Composable
private fun StreamingServerRow(
    row: NetworkServerRow,
    onClick: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val unreachable = row.availability == ServerAvailability.ENROLLED_UNREACHABLE
    val contentAlpha = if (unreachable) 0.3f else 1f
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = !unreachable, onClick = onClick)
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Cloud,
                contentDescription = null,
                tint = WarmWhiteAccent.copy(alpha = 0.7f * contentAlpha),
                modifier = Modifier.size(voxDims.glyphMd),
            )
            Spacer(modifier = Modifier.width(voxDims.spacerSm))
            Text(
                text = row.source.friendlyName,
                style = MaterialTheme.typography.bodyMedium,
                color = if (unreachable) DimWhite.copy(alpha = 0.3f) else SoftWhite,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.dualMouthAmbiguous && row.lane != null) {
                Spacer(modifier = Modifier.width(voxDims.spacerSm))
                // MarkerPill applies its own 0.18f alpha
                // to the caller-supplied color internally (MarkerPill.kt:76); a
                // caller-side alpha baked into `color` is silently OVERWRITTEN,
                // so the unreachable row's pill background would never dim. Pass the
                // undimmed color and apply contentAlpha via Modifier.alpha — the
                // same idiom NetworkSourceIndicator already uses one line below.
                MarkerPill(
                    label = row.lane.name.lowercase().replaceFirstChar { it.uppercase() }, // Title-case parity with ServersSectionSettings.kt's lane tag
                    color = WarmWhiteAccent,
                    modifier = Modifier.alpha(contentAlpha),
                )
            }
            Spacer(modifier = Modifier.width(voxDims.spacerSm))
            NetworkSourceIndicator(modifier = Modifier.alpha(contentAlpha))
        }
        // An unreachable enrolled row would otherwise be a mute
        // dead end (dimmed + non-interactive, no explanation). One dimmed
        // secondary line, register-true about what happened and what to do.
        if (unreachable) {
            Text(
                text = "Unreachable — check the server, or refresh.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.quaternary,
                modifier = Modifier.padding(
                    start = voxDims.horizontalPadding + voxDims.glyphMd + voxDims.spacerSm,
                    end = voxDims.horizontalPadding,
                    bottom = voxDims.spacerXs,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
