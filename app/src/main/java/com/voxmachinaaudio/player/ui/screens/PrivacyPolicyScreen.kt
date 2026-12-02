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
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.CommunityLinks
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

@Composable
fun PrivacyPolicyScreen(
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
            VoxScreenHeader(
                title = "DATA SANCTITY COVENANT",
                onBack = onBack,
            )

            // registry.H9: below-lux breathing room
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            PrivacyPolicyBody()
        }
    }
}

/**
 * Prose-only body of the Privacy Policy.
 *
 * Single-sourced between [PrivacyPolicyScreen] (standalone) and the Legal subpage's
 * inline `CollapsibleSection` (`LegalScreen`). Contains ONLY prose content
 * (Text / Spacer / HorizontalDivider rows) — NO `fillMaxSize`, NO `verticalScroll`,
 * NO `VoxScreenHeader`. The outer scroll and header are the caller's responsibility
 * (standalone screen wraps them; Legal substitutes the collapsible). Violation
 * produces a nested-scroll defect on Compact-Short at font-scale 2.0.
 */
@Composable
fun ColumnScope.PrivacyPolicyBody() {
    val uriHandler = LocalUriHandler.current
    val voxDims = LocalVoxDimensions.current

    Text(
        "Effective date: 2026-06-17",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "By the Forge’s decree, this application honours the sanctity of your data.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "Vox Machina collects no personal data, ever. No accounts, no telemetry, no " +
            "analytics, no third-party SDKs, no advertising identifiers, no fingerprinting. " +
            "All signal processing is performed locally upon your device — your machine " +
            "alone bears witness to the audio it renders.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        // That the list of listener-invoked surfaces has grown is not a broken promise: the "no fingerprinting"
        // language above sits among ad-tech terms (device/user tracking fingerprinting) — an acoustic
        // fingerprint of a SONG identifies the recording, not the listener, and carries no personal
        // identifier, so "no personal data, ever" still holds.
        // The AcoustID contribution write (below) is a FOURTH listener-invoked surface: materially
        // different from the read-only Metadata & Artwork lookup above it — a PERMANENT, PUBLIC write
        // under the listener's own AcoustID account, not merely a query — so it earns its own
        // paragraph, not a bullet folded into the existing enrichment section.
        "Four listener-invoked surfaces transmit data over the network. Each is described " +
            "in full below. All four are disabled until you turn them on, all four list " +
            "the exact fields conveyed, and none carries any identifier that links " +
            "transmissions to you.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "External links — Tapping any external link surfaced within this application " +
            "(such as the community channels exposed under Settings → About → " +
            "Connect with the Forge) hands the request to your device's default " +
            "browser or app. Vox Machina transmits no additional data on your behalf; " +
            "the destination services observe and govern any data they receive under " +
            "their own privacy policies.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "Witnessing (optional)",
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "If you choose to share a USB DAC's silicon descriptor with the Forge — by " +
            "tapping the Witnessing surface within the DAC's diagnostics — the " +
            "application transmits the following, and only the following:",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "  •  the USB descriptor's model string (e.g. \"Snowsky Tiny A\")\n" +
            "  •  the USB Vendor ID and Product ID\n" +
            "  •  a one-time UUID identifying that act of witnessing — not tied to you " +
            "or to your device\n" +
            "  •  the DAC's published alt-setting descriptors: interface number, sample " +
            "format, sample rates, bit depth, channel count, USB Audio Class version, " +
            "and the like",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The Forge records no IP address, no User-Agent, and mints no identifier that " +
            "could link multiple witnesses to a single listener. Two listeners offering " +
            "the same DAC produce indistinguishable transmissions. Witnessed descriptors " +
            "appear, anonymously, in the public Concordance at voxmachina.audio/dossiers.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "Scrobbling (optional)",
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "If you choose to connect a Last.fm or ListenBrainz account, the application " +
            "transmits the following track metadata to the configured service as you " +
            "listen:",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "  •  track title and artist\n" +
            "  •  album, album artist, and track number — when present in the track's tags\n" +
            "  •  duration\n" +
            "  •  the timestamp at which playback began\n" +
            "  •  the MusicBrainz recording identifier — when present in the track's tags\n" +
            "  •  the credentials you have authorised for the configured service, used to " +
            "associate the listen with your own account",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "This feature is disabled by default and requires explicit configuration. " +
            "Pending submissions are queued locally on your device until delivered. " +
            "All data handling by Last.fm and ListenBrainz is governed by their " +
            "respective privacy policies. Vox Machina, the developer, receives none of " +
            "this data.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    // The third listener-invoked network surface: the Metadata & Artwork enrichment pipeline.
    // Structure mirrors the Witnessing / Scrobbling sections above exactly (name, exact-fields list,
    // disabled-by-default statement).
    Text(
        "Metadata & Artwork Enrichment (optional)",
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "If you enable Metadata & Artwork Enrichment, the application transmits an " +
            "acoustic fingerprint of a track's AUDIO — not of you, and not the audio file " +
            "itself — to identify the recording, then queries for matching metadata and " +
            "artwork. The application transmits the following, and only the following:",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        // The MusicBrainz lookup's own `inc` parameter also retrieves genre, ISRC, and composer metadata
        // for the identified recording, in the SAME single request (no new recipient, no new outbound
        // listener data — only the metadata fields the SAME MusicBrainz recording lookup retrieves).
        "  •  a Chromaprint acoustic fingerprint computed from the track's audio — a " +
            "compact hash, not the audio itself — and the track's duration, sent to the " +
            "AcoustID lookup service to identify the recording\n" +
            "  •  a MusicBrainz recording identifier, once resolved, sent to MusicBrainz " +
            "to look up release, artist, genre, ISRC (International Standard Recording " +
            "Code), and composer metadata for the identified recording\n" +
            "  •  a MusicBrainz release identifier, once resolved, sent to the Cover Art " +
            "Archive to look up album artwork",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "This feature is disabled by default and requires two separate, explicit " +
            "opt-ins before any of the above is ever sent: a local toggle enabling the " +
            "on-device fingerprint computation, and a separate network-consent toggle " +
            "enabling the lookups themselves. Neither transmission carries any identifier " +
            "that links it to you or to your device — only the recording's own acoustic " +
            "fingerprint and the metadata identifiers the lookup services themselves " +
            "return. AcoustID, MusicBrainz, and the Cover Art Archive (served via the " +
            "Internet Archive) each govern their own data handling under their own terms; " +
            "Vox Machina, the developer, receives none of this data.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    // The fourth listener-invoked network surface.
    // Structure mirrors the sections above (name, exact-fields list,
    // disabled-by-default statement) but is materially different in kind:
    // this is a PERMANENT, PUBLIC WRITE under the listener's OWN AcoustID
    // account, not a read-only lookup — so its own paragraph says so
    // plainly, distinct from the read-only framing above it.
    Text(
        "AcoustID Contribution (optional)",
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "Should you choose to contribute fingerprints back to AcoustID, the application " +
            "transmits the following, and only the following, to AcoustID's `/v2/submit` " +
            "endpoint, under your own AcoustID account — never the developer's:",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "  •  the Chromaprint acoustic fingerprint and duration of each song you select — " +
            "the same fingerprint computed locally for the Metadata & Artwork Enrichment " +
            "lookup above\n" +
            "  •  the song's title, artist, and album, when present in its tags\n" +
            "  •  your own personal AcoustID API key, entered by you and stored only on " +
            "this device, which AcoustID uses to attribute the contribution to your account",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "This feature is disabled by default and requires its own separate, explicit " +
            "opt-in, distinct from the Metadata & Artwork Enrichment lookup toggle above — " +
            "offering fingerprints back to AcoustID is a materially different act from a " +
            "read-only lookup. Anything you offer becomes part of AcoustID's public " +
            "archive: it is published in their daily open-data releases under a Creative " +
            "Commons Attribution-ShareAlike license, attributed to your AcoustID account " +
            "and free for anyone, including other software, to reuse. Once given, it " +
            "cannot be recalled. AcoustID reviews each contribution on its own terms; the " +
            "Engine cannot promise that what you offer will be kept, or matched to any " +
            "particular recording. AcoustID governs its own data handling under its own " +
            "terms; Vox Machina, the developer, receives none of this data.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "USB Host Permission",
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "The application requires USB host permission to communicate with USB audio " +
            "devices. This permission is used exclusively for isochronous audio output " +
            "and is never used to access data on connected devices.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    Text(
        "Bluetooth",
        style = MaterialTheme.typography.bodyLarge,
        color = SoftWhite,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    Text(
        "When you route playback to a Bluetooth audio device, the application " +
            "reads that device's identity and negotiated codec so the link's " +
            "fidelity can be shown to you. This permission is used exclusively " +
            "to witness the connection — it pairs nothing, dials nothing, and " +
            "reads nothing of the device beyond the audio link. No Bluetooth " +
            "data leaves your device, and the Forge retains none.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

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
        CommunityLinks.EMAIL_PRIVACY_ADDRESS,
        style = MaterialTheme.typography.bodySmall,
        color = WarmWhiteAccent,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable { uriHandler.openUri(CommunityLinks.EMAIL_PRIVACY) },
    )

    Spacer(modifier = Modifier.height(voxDims.spacerLg))
}
