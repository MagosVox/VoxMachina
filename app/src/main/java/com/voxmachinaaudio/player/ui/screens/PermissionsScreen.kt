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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Permissions screen.
 *
 * Sibling to Licenses and Attributions, Privacy Policy, and Connect with the
 * Forge under Settings → About. Visual register mirrors the canonical About-
 * cluster sibling pattern (PrivacyPolicyScreen): section titles as `bodyLarge`
 * `SoftWhite` left-aligned (no centering, no lux underline — those are screen-
 * header monopoly canon, not sub-section treatment); body as `bodySmall`
 * `DimWhite`; HorizontalDivider with `voxDims.spacerMd` above and below.
 *
 * Codex register for the prose: doctrinal third-person. Lyrical section
 * titles. Library attributions named where a permission is merged in by a
 * bundled library. The closing negative-list is doctrinal — what the
 * Engine refuses to ask is the same confession discipline as what it asks for.
 *
 * Copy text is locked: any change to the copy must be ratified before it ships.
 *
 * "On the Outward Voice": the network permission serves FOUR listener-invoked egress paths
 * (`Doctrine/bounded_egress_paths.md`), not scrobble alone; the section must not frame it as
 * scrobble-only.
 *
 * No expandable rows — the page reads top-to-bottom.
 */
@Composable
fun PermissionsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current

    // Reading-column end state.
    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
        ) {
            // Header — registry.H1–H5.
            VoxScreenHeader(
                title = "PERMISSIONS",
                onBack = onBack,
            )

            // registry.H9: below-lux breathing room — caller installs voxDims.spacerLg.
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            PermissionsBody()
        }
    }
}

/**
 * Prose-only body of the Permissions surface.
 *
 * Single-sourced between [PermissionsScreen] (standalone) and the Legal subpage's
 * inline `CollapsibleSection` (`LegalScreen`). Contains ONLY prose content
 * (Text / Spacer / HorizontalDivider rows) — NO `fillMaxSize`, NO `verticalScroll`,
 * NO `VoxScreenHeader`. The outer scroll and header are the caller's responsibility
 * (standalone screen wraps them; Legal substitutes the collapsible). Violation
 * produces a nested-scroll defect on Compact-Short at font-scale 2.0.
 */
@Composable
fun ColumnScope.PermissionsBody() {
    val voxDims = LocalVoxDimensions.current

    // ---- Page intro ----
    Text(
        "Every permission the Engine requests that governs access to the device " +
            "or to the listener's data is named here, with the use to which it " +
            "is put. Where a permission is introduced by a bundled library rather " +
            "than by the Engine's own hand, the library is named also. The Engine " +
            "asks for what it requires, and asks for nothing more.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    SectionDivider(voxDims.spacerMd)

    // ---- On the Reading of Files ----
    SectionTitle("On the Reading of Files")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The library cannot be assembled without reading the files that " +
            "compose it. The Engine reads audio files from device storage " +
            "and SD card, decodes them for playback, and renders the artwork " +
            "the files themselves carry. It reads. It does not write. No " +
            "sample, no tag, no byte of any user audio file is altered by " +
            "the Engine. The thumbnails the Engine generates for its own " +
            "use are kept in the Engine's private cache, never alongside " +
            "the music.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Read media audio — Android 13 and above. Read external " +
            "storage — Android 12 and below.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    // ---- On the Wireless Witness ----
    SectionTitle("On the Wireless Witness")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "When the listener routes playback to a Bluetooth audio device, the " +
            "Engine reads that device's identity and the codec the link has " +
            "negotiated — so the truth of the link may be shown plainly, as " +
            "every link the Engine drives is shown. It reads only what the " +
            "connection already declares. It pairs no device, places no call, " +
            "touches no other Bluetooth profile, and transmits nothing. The " +
            "permission is requested only when a Bluetooth route is first chosen; " +
            "on Android 11 and below it is not a runtime permission at all.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Nearby devices (Bluetooth) — Android 12 and above. Bluetooth — " +
            "Android 11 and below, install-time only.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    // On the Outward Voice.
    // The Engine's
    // outward voice serves FOUR listener-invoked egress rites per
    // Doctrine/bounded_egress_paths.md (scrobble / Witnessing / enrichment
    // lookup / AcoustID contribution); this section names all four.
    SectionTitle("On the Outward Voice")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The Engine speaks to no remote system except where the listener has " +
            "commanded it. Its outward voice serves four listener-invoked rites, " +
            "and no others — each opt-in, each silent until the listener calls " +
            "it, none bearing the listener's identity save where the listener " +
            "knowingly gives it.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The scrobble dispatches a “now playing” and a play-completion " +
            "testimony to Last.fm or to ListenBrainz, services the listener " +
            "configures and authorizes in Settings. The Witnessing, when the " +
            "listener invokes it from a connected DAC, offers that device's " +
            "public hardware descriptor to the Forge's open Concordance — the " +
            "silicon at the far end of the cable, never the listener and never " +
            "the host device. Metadata enrichment, once the listener enables it, " +
            "sends an acoustic fingerprint of a track's audio — a hash, never the " +
            "audio itself — to AcoustID to name the recording, then follows with " +
            "metadata and artwork queries to MusicBrainz and the Cover Art " +
            "Archive. The contribution, should the listener separately choose it, " +
            "offers fingerprints back to AcoustID under the listener's own " +
            "account — a permanent, public act the listener alone elects, and the " +
            "only rite that publishes a record permanently and publicly under the " +
            "listener's own name.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The outward voice draws on three permissions — one to reach the rites " +
            "above, and two the Engine's background scheduler introduces to keep " +
            "queued work durable across loss of signal and across reboot. Each " +
            "is named below, with the bounds of its use.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    // Sub-paragraph: Full network access
    SubLabel("Full network access")
    Text(
        "— to reach the endpoints of the rites named above, and it lies idle " +
            "while every one of them is dormant. The Engine does not report " +
            "analytics. It does not transmit crash records. It does not phone " +
            "home, does not measure the listener, does not advertise, does not " +
            "upload the library, and calls no server the listener has not " +
            "invoked.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    LibraryAttribution(
        "Introduced by OkHttp, the HTTP client through which these voices speak.",
        voxDims.spacerSm,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    // Sub-paragraph: View network connections
    SubLabel("View network connections")
    Text(
        "— to detect when connectivity returns. When an outward dispatch " +
            "cannot be delivered, the Engine does not lose it — the testimony " +
            "is queued, and the queue waits for signal. This permission " +
            "reads connection state. It transmits nothing.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    LibraryAttribution(
        "Introduced by WorkManager, Android's standard background scheduler.",
        voxDims.spacerSm,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    // Sub-paragraph: Run at startup
    SubLabel("Run at startup")
    Text(
        "— to restore durable background work after a device reboot: a queued " +
            "outward dispatch, or the Engine's own local upkeep such as library " +
            "rediscovery, preserved across the restart. This permission is not " +
            "exclusive to the outward voice; the Engine's background scheduler " +
            "holds it for any durable task. The Engine does not auto-launch the " +
            "player at boot. The Engine does not auto-play.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    LibraryAttribution(
        "Introduced by WorkManager.",
        voxDims.spacerSm,
    )

    SectionDivider(voxDims.spacerMd)

    // ---- On the Standing Notice ----
    SectionTitle("On the Standing Notice")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "While the Engine plays, it raises a standing notice — the panel that " +
            "names the track and bears the transport controls, so that playback " +
            "may be governed without returning to the application. On Android 13 " +
            "and above, the platform asks the listener's leave before any notice " +
            "may be shown. Deny it, and playback continues unharmed; only the " +
            "notice is withheld.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Post notifications — Android 13 and above.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    SectionTitle("On the Sustaining of the Rite")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Playback is conducted by a foreground service — the means by which " +
            "Android permits the Engine to continue rendering while the listener " +
            "turns to other work. The Engine declares its service to be one of " +
            "media playback, and nothing else. The service runs only while there " +
            "is audio to render, and it ends when playback ends. It is granted " +
            "at install; no dialog is shown.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Foreground service; foreground service — media playback. Granted at install.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    // ---- On the Vigil ----
    SectionTitle("On the Vigil")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "While the signal is in flight, the Engine asks the device not to " +
            "sleep. The lock is partial — the processor is held, the " +
            "screen is not. The lock is released at the moment playback " +
            "stops.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Wake lock.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    // ---- Against the Doze ----
    SectionTitle("Against the Doze")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The listener may ask the platform to exempt the Engine from battery " +
            "optimization, so that a long rite — a full album, a high-resolution " +
            "file borne over USB — is not cut short when the device moves to doze. " +
            "The Engine offers this only as a choice; it is the listener's to grant " +
            "or withhold, and the platform's to honor. Playback proceeds either way, " +
            "but an unexempted device may, by its own power-saving hand, end a long " +
            "playback before its time.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Request to ignore battery optimizations — surfaced only as an option, " +
            "never demanded.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    // ---- Of the Hand Beyond the Forge ----
    SectionTitle("Of the Hand Beyond the Forge")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "At launch, the Engine asks Google Play for three verdicts: whether " +
            "this installed copy is licensed; whether the application binary " +
            "is recognized as a build Play itself signed; whether the device " +
            "meets Play's integrity baseline. What Play decides, Play decides " +
            "— by rules of its own making, in a court that lies beyond " +
            "the Engine's reach. The Engine does not retain the verdicts, " +
            "does not retransmit them, does not act upon them by hand of " +
            "its own. They pass through its threshold and are gone.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Play Integrity API — App licensing, Application integrity, " +
            "Device integrity verdicts. No Android <uses-permission> " +
            "declaration is required.",
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )

    SectionDivider(voxDims.spacerMd)

    // ---- What the Engine Refuses to Ask ----
    SectionTitle("What the Engine Refuses to Ask")

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The Engine does not ask for the camera. The Engine does not ask " +
            "for the microphone. The Engine does not ask for location, " +
            "contacts, calendar, messages, call logs, or the advertising " +
            "identifier. The Engine does not ask permission to install " +
            "other applications. The Engine does not run as a device " +
            "administrator. The Engine asks for no permission it does not " +
            "itself exercise. The entries above are the complete list of permissions " +
            "that govern access to the device or to the listener's data.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerLg))
}

/**
 * Section title — `bodyLarge` `SoftWhite`, left-aligned. Matches the canonical
 * About-cluster sibling pattern (PrivacyPolicyScreen "Scrobbling (optional)",
 * "USB Host Permission", "Contact"). No centering, no lux underline — the
 * lux is screen-header monopoly canon (`registry.H5`); within-page section
 * heads belong to the simpler `bodyLarge` register.
 */
@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )
}

/**
 * Inline italic lead-in for the three network-permission sub-paragraphs under
 * "On the Outward Voice". The em-dash opening of the body paragraph that
 * follows ("— to reach the endpoints of the rites named above…") makes the
 * body a continuation clause of the sub-label; together they read as a
 * permission-name : description pair.
 */
@Composable
private fun SubLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = SoftWhite,
    )
}

@Composable
private fun LibraryAttribution(text: String, topSpace: androidx.compose.ui.unit.Dp) {
    Spacer(modifier = Modifier.height(topSpace))
    Text(
        text,
        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
        color = DimWhite.copy(alpha = 0.7f),
    )
}

@Composable
private fun SectionDivider(spacer: androidx.compose.ui.unit.Dp) {
    Spacer(modifier = Modifier.height(spacer))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(spacer))
}
