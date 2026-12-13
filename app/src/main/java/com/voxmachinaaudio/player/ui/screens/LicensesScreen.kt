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
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Licenses and Attributions screen.
 *
 * Displays full license text for all third-party libraries bundled
 * in the application binary. Satisfies BSD 3-Clause, LGPL 2.1,
 * and Apache 2.0 attribution requirements.
 */
@Composable
fun LicensesScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val voxDims = LocalVoxDimensions.current

    // Load bundled license texts from assets
    val libflacLicense = remember {
        context.assets.open("licenses/LIBFLAC_LICENSE.txt")
            .bufferedReader().use { it.readText() }
    }
    val ffmpegLicense = remember {
        context.assets.open("licenses/FFMPEG_LICENSE.txt")
            .bufferedReader().use { it.readText() }
    }
    // Chromaprint LGPL 2.1 notice, mirrors the FFmpeg entry's own load pattern exactly.
    val chromaprintLicense = remember {
        context.assets.open("licenses/CHROMAPRINT_LICENSE.txt")
            .bufferedReader().use { it.readText() }
    }
    // taglib dual LGPL 2.1 / MPL 1.1 (vendored upstream, pinned to v2.3.1; see
    // app/src/main/cpp/third_party/taglib/VENDORING.md) plus the Kyant0
    // Android wrapper's own Apache 2.0 notice (release 1.0.6).
    val taglibLicense = remember {
        context.assets.open("licenses/TAGLIB_LICENSE_LGPL.txt")
            .bufferedReader().use { it.readText() }
    }
    val taglibWrapperLicense = remember {
        context.assets.open("licenses/TAGLIB_WRAPPER_LICENSE_APACHE.txt")
            .bufferedReader().use { it.readText() }
    }
    val ownLicense = remember {
        context.assets.open("licenses/LICENSE")
            .bufferedReader().use { it.readText() }
    }
    val ownAdditionalTerms = remember {
        context.assets.open("licenses/ADDITIONAL-TERMS.md")
            .bufferedReader().use { it.readText() }
    }

    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd),
        ) {
            // ---- Header ----
            // Back glyph migrates into VoxScreenHeader (registry.H8 in-line discipline).
            // Standalone back Row removed. Raw Text with letterSpacing=2.sp drift removed;
            // VoxScreenHeader provides canonical glyph form + tiered fallback + lux underline
            // (registry.H1/H2/H3/H4/H5). registry.H9: below-lux spacer is caller responsibility.
            VoxScreenHeader(
                title = "LICENSES AND ATTRIBUTIONS",
                onBack = onBack,
            )

            // registry.H9: below-lux breathing room — caller installs voxDims.spacerLg.
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            Text(
                OWN_NOTICE,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            LicenseEntry(
                name = "Vox Machina",
                licenseType = "GNU General Public License, version 3 only",
                licenseText = ownLicense,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            LicenseEntry(
                name = "Vox Machina",
                licenseType = "Vox Machina: License and Additional Terms",
                licenseText = ownAdditionalTerms,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            Text(
                "This application uses the following open-source libraries and measurement data.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            // ---- libFLAC ----
            LicenseEntry(
                name = "libFLAC",
                summary = "FLAC audio decoding via JNI bridge",
                licenseType = "BSD 3-Clause",
                sourceUrl = "https://xiph.org/flac/",
                licenseText = libflacLicense,
                onSourceTap = { uriHandler.openUri("https://xiph.org/flac/") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- FFmpeg ----
            LicenseEntry(
                name = "FFmpeg 7.1",
                summary = "Audio container demuxing and decoding via JNI bridge",
                licenseType = "LGPL 2.1",
                sourceUrl = "https://ffmpeg.org/download.html",
                licenseText = ffmpegLicense,
                onSourceTap = { uriHandler.openUri("https://ffmpeg.org/download.html") },
                extraNote = "Linked dynamically via shared libraries (.so) per LGPL 2.1 \u00a76(b).",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Chromaprint ----
            // Mirrors the FFmpeg entry above exactly (dynamic .so + relink-offer posture).
            LicenseEntry(
                name = "Chromaprint 1.5.1",
                summary = "Native audio fingerprinting (AcoustID identification) via JNI bridge",
                licenseType = "LGPL 2.1",
                sourceUrl = "https://github.com/acoustid/chromaprint",
                licenseText = chromaprintLicense,
                onSourceTap = { uriHandler.openUri("https://github.com/acoustid/chromaprint") },
                extraNote = "Linked dynamically via shared library (.so) per LGPL 2.1 §6(b).",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- taglib ----
            // Upstream taglib is dual-licensed LGPL 2.1 / MPL 1.1; Vox
            // Machina elects LGPL 2.1.
            //
            // Discharge is §6(a), not §6(b): unlike
            // FFmpeg/Chromaprint (unmodified, separately-linked .so → clean
            // §6(b) via upstream), taglib here is (1) MODIFIED — a one-file
            // include-guard patch to fileref_ext.cpp — and (2) STATICALLY
            // archived into the combined libvoxmachina_taglib.so alongside
            // our own JNI bridge. So it is not a separately-replaceable .so;
            // the honest discharge is §6(a): complete corresponding source
            // PUBLISHED (upstream v2.3.1 + our patch + build recipe) at the
            // VoxMachinaPublic mirror, plus the Vox Machina object code for
            // relinking the combined library on request.
            //
            // Pinned to v2.3.1 (see cpp/third_party/taglib/VENDORING.md
            // for the full provenance record). This entry additionally
            // folds in fileref_ext.h/.cpp (taglib-derived, NOT the Kyant0
            // Apache wrapper; see the credit entry below).
            LicenseEntry(
                name = "taglib 2.3.1",
                summary = "Audio tag read/write (metadata capture + write-back) via JNI bridge",
                licenseType = "LGPL 2.1 (dual MPL 1.1)",
                sourceUrl = "https://github.com/MagosVox/VoxMachinaPublic/tree/main/source/taglib",
                licenseText = taglibLicense,
                onSourceTap = { uriHandler.openUri("https://github.com/MagosVox/VoxMachinaPublic/tree/main/source/taglib") },
                extraNote = "Statically archived into a combined shared library; complete " +
                    "corresponding source published per LGPL 2.1 §6(a). Vox Machina compiles " +
                    "in only the tag formats it writes (MPEG/ID3, Vorbis/FLAC/Ogg/Opus, MP4, " +
                    "APE/WavPack) — RIFF/WAV/AIFF/DSD/ASF/tracker/Matroska/Shorten/TrueAudio " +
                    "support is compiled out. Includes fileref_ext.h/fileref_ext.cpp — a " +
                    "Kyant0-authored IOStream-constructible variant of taglib's own fileref.cpp " +
                    "resolver, which itself carries taglib's original LGPL-2.1/MPL-1.1 dual " +
                    "license and copyright — licensed and treated identically to the rest of " +
                    "taglib above, LGPL 2.1 elected; Vox Machina additionally patched it " +
                    "(restored #ifdef TAGLIB_WITH_* format guards) to compile against the " +
                    "cherry-picked format subset above. The complete corresponding source — " +
                    "upstream v2.3.1, the Vox Machina patch, and the build recipe — is " +
                    "published at the Source link above. The object code needed to relink the " +
                    "combined library against a modified taglib is available on request.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Kyant0 — design-attribution credit (NOT compiled code) ----
            // Recast from a license entry to a design-attribution credit. The only two files vendored
            // from Kyant0/taglib (fileref_ext.h/.cpp) are BOTH taglib-derived
            // LGPL/MPL — folded into the taglib entry above, not here. The
            // fork's own JNI marshalling code, which IS Apache-2.0, was
            // deliberately NOT vendored. This entry exists solely to credit
            // Kyant0's fd-based construction technique; it does not assert
            // that an Apache-2.0 artifact is compiled into this app.
            LicenseEntry(
                name = "Kyant0 — design credit",
                summary = "The fd-based FileStream construction technique this bridge's " +
                    "design follows is credited to Kyant0/taglib. No Apache-2.0-licensed " +
                    "code from that project is compiled into this app — the two files this " +
                    "app actually vendors from it are taglib-derived LGPL/MPL (see the " +
                    "taglib entry above).",
                licenseType = "Apache 2.0 (Kyant0's own project — credit only, not compiled)",
                sourceUrl = "https://github.com/Kyant0/taglib",
                licenseText = taglibWrapperLicense,
                onSourceTap = { uriHandler.openUri("https://github.com/Kyant0/taglib") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- AndroidX / Jetpack Compose / Kotlin ----
            LicenseEntry(
                name = "AndroidX, Jetpack Compose, Kotlin Coroutines",
                summary = "UI framework, lifecycle, navigation, data persistence",
                licenseType = "Apache 2.0",
                sourceUrl = "https://developer.android.com/jetpack",
                licenseText = APACHE_2_0_NOTICE,
                onSourceTap = { uriHandler.openUri("https://developer.android.com/jetpack") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Coil ----
            LicenseEntry(
                name = "Coil",
                summary = "Image loading for album artwork",
                licenseType = "Apache 2.0",
                sourceUrl = "https://coil-kt.github.io/coil/",
                licenseText = APACHE_2_0_NOTICE,
                onSourceTap = { uriHandler.openUri("https://coil-kt.github.io/coil/") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- sh.calvin.reorderable ----
            // Drag-to-reorder mechanism for the manual playlist detail surface. Apache-2.0
            // license; pure Compose dependency consumed at its public API
            // (rememberReorderableLazyListState + ReorderableItem +
            // Modifier.draggableHandle). No Vox-local shim.
            LicenseEntry(
                name = "sh.calvin.reorderable",
                summary = "Drag-to-reorder for LazyColumn (manual playlist surface)",
                licenseType = "Apache 2.0",
                sourceUrl = "https://github.com/Calvin-LL/Reorderable",
                licenseText = APACHE_2_0_NOTICE,
                onSourceTap = { uriHandler.openUri("https://github.com/Calvin-LL/Reorderable") },
                extraNote = "Version 3.1.0. Adopted in lieu of a hand-rolled drag " +
                    "state machine after the Rite of the Manifest Hand's in-tree " +
                    "implementation was reverted (2026-05-27); the library is the " +
                    "canonical Compose reorder mechanism and is consumed at its " +
                    "public API surface with no shim.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Room ----
            LicenseEntry(
                name = "Room",
                summary = "Local database for library metadata",
                licenseType = "Apache 2.0",
                sourceUrl = "https://developer.android.com/training/data-storage/room",
                licenseText = APACHE_2_0_NOTICE,
                onSourceTap = { uriHandler.openUri("https://developer.android.com/training/data-storage/room") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- OkHttp ----
            LicenseEntry(
                name = "OkHttp",
                summary = "HTTP client for network requests",
                licenseType = "Apache 2.0",
                sourceUrl = "https://square.github.io/okhttp/",
                licenseText = APACHE_2_0_OKHTTP_NOTICE,
                onSourceTap = { uriHandler.openUri("https://square.github.io/okhttp/") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- AutoEQ measurement profiles ----
            LicenseEntry(
                name = "AutoEQ measurement profiles",
                summary = "In-app GraphicEQ headphone correction profiles",
                licenseType = "MIT",
                sourceUrl = "https://github.com/jaakkopasanen/AutoEq",
                licenseText = AUTOEQ_MIT_NOTICE,
                onSourceTap = { uriHandler.openUri("https://github.com/jaakkopasanen/AutoEq") },
                extraNote = "Profiles sourced from community reviewers including oratory1990, " +
                    "Super Review, ToneDeafMonk, HypetheSonics, freeryder05, Innerfidelity, " +
                    "and Headphone.com Legacy. Packaged for distribution by timschneeb/" +
                    "AutoEqPackages (github.com/timschneeb/AutoEqPackages). " +
                    "Commercial measurements (Rtings, crinacle) are not included.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- libbs2b crossfeed ----
            LicenseEntry(
                name = "libbs2b",
                summary = "Bauer stereophonic-to-binaural crossfeed algorithm",
                licenseType = "MIT",
                sourceUrl = "http://bs2b.sourceforge.net/",
                licenseText = BS2B_MIT_NOTICE,
                onSourceTap = { uriHandler.openUri("http://bs2b.sourceforge.net/") },
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Singularity ambient (Pixabay) ----
            // License text is pasted in by hand (Pixabay's license summary page is behind
            // Cloudflare and
            // cannot be fetched headlessly); placeholder is TODO-marked.
            LicenseEntry(
                name = "Singularity ambient — Kerr black hole render",
                summary = "Photo-real Kerr black hole accretion disk loop used in the Singularity ambient picker entry",
                licenseType = "Pixabay Content License",
                sourceUrl = "https://pixabay.com/videos/black-hole-space-universe-galaxy-238264/",
                licenseText = PIXABAY_CONTENT_LICENSE_NOTICE,
                onSourceTap = { uriHandler.openUri("https://pixabay.com/videos/black-hole-space-universe-galaxy-238264/") },
                extraNote = "Rendered by Pixabay user “u_l0oiolyzfi” " +
                    "(https://pixabay.com/users/u_l0oiolyzfi-46727768/). " +
                    "Re-encoded to HEVC, picture otherwise unmodified, per the Pixabay Content License.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Glass Vigil ambient (Pexels — Phil Desforges) ----
            // License text is the verbatim
            // Pexels Free License terms, pinned in `PEXELS_FREE_LICENSE_NOTICE` below.
            // Asset originally surfaced via an Ejra VFX YouTube re-upload (1080p); the
            // upstream Pexels master by Phil Desforges (4K) is the lawful authoritative
            // source-of-record and the asset shipped in the APK.
            LicenseEntry(
                name = "Glass Vigil ambient — Raindrops Flowing on Glass",
                summary = "4K rain-on-glass loop used in the Glass Vigil ambient picker entry",
                licenseType = "Pexels Free License",
                sourceUrl = "https://www.pexels.com/video/raindrops-flowing-on-glass-15161525/",
                licenseText = PEXELS_FREE_LICENSE_NOTICE,
                onSourceTap = { uriHandler.openUri("https://www.pexels.com/video/raindrops-flowing-on-glass-15161525/") },
                extraNote = "Created by Phil Desforges (https://www.pexels.com/@storybyphil/). " +
                    "Source seamlessly looped, audio track stripped and re-encoded to HEVC in DaVinci Resolve " +
                    "prior to ingestion. Pexels Free License is attribution-optional; we " +
                    "credit doctrinally. See attributions/glass_vigil/PROVENANCE.txt for " +
                    "SHA-256.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Vesper Smoke ambient (Pixabay) ----
            LicenseEntry(
                name = "Vesper Smoke ambient — smoke trails",
                summary = "4K smoke loop used in the Vesper Smoke ambient picker entry",
                licenseType = "Pixabay Content License",
                sourceUrl = "https://pixabay.com/videos/smoke-smoking-cigarette-smoke-trail-345357/",
                licenseText = PIXABAY_CONTENT_LICENSE_NOTICE,
                onSourceTap = { uriHandler.openUri("https://pixabay.com/videos/smoke-smoking-cigarette-smoke-trail-345357/") },
                extraNote = "Created by Pixabay user “doktorkleinmusic” " +
                    "(https://pixabay.com/users/doktorkleinmusic-5871510/); AI-generated per its Pixabay page. " +
                    "Layered over a blurred copy of itself, brightened and re-encoded to HEVC; " +
                    "tinted by the album’s colours at display time, per the Pixabay Content License.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Noospherica ambient (Pixabay) ----
            LicenseEntry(
                name = "Noospherica ambient — network loop",
                summary = "4K network loop used in the Noospherica ambient picker entry",
                licenseType = "Pixabay Content License",
                sourceUrl = "https://pixabay.com/videos/network-loop-energy-technology-12716/",
                licenseText = PIXABAY_CONTENT_LICENSE_NOTICE,
                onSourceTap = { uriHandler.openUri("https://pixabay.com/videos/network-loop-energy-technology-12716/") },
                extraNote = "Created by Pixabay user “NewHumanDesigns” " +
                    "(https://pixabay.com/users/newhumandesigns-8896/). " +
                    "Brightened and re-encoded to HEVC; " +
                    "tinted by the album’s colours at display time, per the Pixabay Content License.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Aetheric Motes ambient (Pixabay) ----
            LicenseEntry(
                name = "Aetheric Motes ambient — drifting dust",
                summary = "Dust loop used in the Aetheric Motes ambient picker entry",
                licenseType = "Pixabay Content License",
                sourceUrl = "https://pixabay.com/videos/dust-glitter-particles-space-138556/",
                licenseText = PIXABAY_CONTENT_LICENSE_NOTICE,
                onSourceTap = { uriHandler.openUri("https://pixabay.com/videos/dust-glitter-particles-space-138556/") },
                extraNote = "Created by Pixabay user “Kabazjaka” " +
                    "(https://pixabay.com/users/kabazjaka-23347765/). " +
                    "Layered with flipped, mirrored and smaller copies of itself and an enlarged, blurred, slowed copy, " +
                    "shortened to a 20-second loop, brightened and re-encoded to HEVC; " +
                    "tinted by the album’s colours at display time, per the Pixabay Content License.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Lightfall ambient (Pixabay) ----
            LicenseEntry(
                name = "Lightfall ambient — light streaks",
                summary = "Light-streak loop used in the Lightfall ambient picker entry",
                licenseType = "Pixabay Content License",
                sourceUrl = "https://pixabay.com/videos/love-greetings-abstract-love-26344/",
                licenseText = PIXABAY_CONTENT_LICENSE_NOTICE,
                onSourceTap = { uriHandler.openUri("https://pixabay.com/videos/love-greetings-abstract-love-26344/") },
                extraNote = "Created by Pixabay user “motionstock” " +
                    "(https://pixabay.com/users/motionstock-13298494/). " +
                    "Stripped of its colour and re-encoded to HEVC; " +
                    "tinted by the album’s colours at display time, per the Pixabay Content License.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- MusicBrainz (data source, not a bundled library) ----
            // Core data is CC0, but MusicBrainz's own guidelines require attribution and
            // forbid implying endorsement.
            LicenseEntry(
                name = "MusicBrainz",
                summary = "Recording/release metadata lookup for the Metadata & Artwork enrichment pipeline",
                licenseType = "CC0 (attribution required by guidelines)",
                sourceUrl = "https://musicbrainz.org/",
                licenseText = MUSICBRAINZ_ATTRIBUTION_NOTICE,
                onSourceTap = { uriHandler.openUri("https://musicbrainz.org/") },
                extraNote = "Metadata provided by MusicBrainz. Vox Machina does not imply " +
                    "MusicBrainz's endorsement of this application.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Cover Art Archive (data source) ----
            // Images are served via the Internet Archive and carry varying per-image
            // licenses; no blanket license assumption.
            LicenseEntry(
                name = "Cover Art Archive",
                summary = "Album artwork lookup for the Metadata & Artwork enrichment pipeline",
                licenseType = "Varies per image (see individual releases)",
                sourceUrl = "https://coverartarchive.org/",
                licenseText = COVER_ART_ARCHIVE_ATTRIBUTION_NOTICE,
                onSourceTap = { uriHandler.openUri("https://coverartarchive.org/") },
                extraNote = "Cover art served by the Cover Art Archive, hosted by the " +
                    "Internet Archive. Individual images carry their own licenses set by " +
                    "their contributors — Vox Machina makes no blanket license claim over " +
                    "fetched artwork.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- AcoustID (data source) ----
            // `/v2/lookup` for identification; `/v2/submit` contribution (opt-in, off by
            // default, submitted under the listener's OWN AcoustID key, never the
            // developer's).
            LicenseEntry(
                name = "AcoustID",
                summary = "Acoustic fingerprint lookup (audio-to-recording identification) for the Metadata & Artwork enrichment pipeline",
                licenseType = "Registered application API key + usage terms",
                sourceUrl = "https://acoustid.org/",
                licenseText = ACOUSTID_ATTRIBUTION_NOTICE,
                onSourceTap = { uriHandler.openUri("https://acoustid.org/") },
                extraNote = "Recording identification provided by the AcoustID web service. " +
                    "For identification lookups, Vox Machina sends only a Chromaprint acoustic " +
                    "fingerprint of the audio (a hash, not the audio itself) and reads matching " +
                    "recordings. Contributing fingerprints back to AcoustID's `/v2/submit` " +
                    "endpoint is a separate, opt-in feature, off by default; when enabled, the " +
                    "contribution is attributed to your own AcoustID account — never the developer's.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            // ---- Discogs (data source) ----
            // Discogs' own API Terms of Service require this
            // exact notice; mirrors the MusicBrainz/AcoustID extraNote
            // pattern verbatim.
            LicenseEntry(
                name = "Discogs",
                summary = "Release metadata lookup (label/catalog number/genre and more) for the Metadata & Artwork enrichment pipeline",
                licenseType = "Registered application Consumer Key/Secret + usage terms",
                sourceUrl = "https://www.discogs.com",
                licenseText = DISCOGS_ATTRIBUTION_NOTICE,
                onSourceTap = { uriHandler.openUri("https://www.discogs.com") },
                extraNote = "This application uses Discogs' API but is not affiliated with, " +
                    "sponsored, or endorsed by Discogs. Discogs is a trademark of Zink Media LLC.",
            )

            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }
    }
}

/**
 * Collapsible license entry. Header shows name and license type;
 * tapping expands to reveal the full license text.
 */
@Composable
private fun LicenseEntry(
    name: String,
    licenseType: String,
    licenseText: String,
    summary: String? = null,
    sourceUrl: String? = null,
    onSourceTap: (() -> Unit)? = null,
    extraNote: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }

    Column {
        // Header row — tap to expand/collapse
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = SoftWhite,
                )
                Text(
                    if (summary != null) "$summary \u2022 $licenseType" else licenseType,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.lead,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = DimWhite,
            )
        }

        // Source link
        if (sourceUrl != null && onSourceTap != null) {
            Text(
                sourceUrl,
                style = MaterialTheme.typography.bodySmall,
                color = WarmWhiteAccent.copy(alpha = 0.7f),
                modifier = Modifier
                    .clickable(onClick = onSourceTap)
                    .padding(vertical = 2.dp),
            )
        }

        if (extraNote != null) {
            Text(
                extraNote,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        // Collapsible license text
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            Text(
                licenseText,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                ),
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            )
        }
    }
}

private val OWN_NOTICE = """
Vox Machina
Copyright (C) 2026 MagosVox

Vox Machina was created by MagosVox.

This program comes with ABSOLUTELY NO WARRANTY.

This is free software. You may copy, modify and convey it under the GNU
General Public License, version 3 only, with the additional terms and the
additional permission that come with it.
""".trimIndent()

/**
 * Standard Apache 2.0 notice for AndroidX, Compose, Coil, Room, and
 * other Google/JetBrains libraries.
 */
private val APACHE_2_0_NOTICE = """
Copyright The Android Open Source Project / JetBrains s.r.o.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
""".trimIndent()

/**
 * Apache 2.0 notice for OkHttp (Square, Inc.).
 * Separate from the AndroidX/JetBrains entry — different copyright holder.
 */
private val APACHE_2_0_OKHTTP_NOTICE = """
Copyright 2019 Square, Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
""".trimIndent()

/**
 * MIT License notice for AutoEQ (jaakkopasanen/AutoEq) and the AutoEqPackages
 * distribution layer (timschneeb/AutoEqPackages).
 *
 * The bundled GraphicEQ profiles are derived works produced by the AutoEQ
 * optimisation pipeline from community measurement data. The MIT license
 * requires this notice to accompany any redistribution.
 */
/**
 * Pixabay Content License notice, verbatim text covering the Singularity ambient's
 * Kerr black hole video asset (uploader: u_l0oiolyzfi) and the Vesper Smoke ambient's
 * smoke video asset (uploader: doktorkleinmusic), the Noospherica ambient's network
 * video asset (uploader: NewHumanDesigns), the Aetheric Motes ambient's dust video
 * asset (uploader: Kabazjaka) and the Lightfall ambient's light-streak video asset
 * (uploader: motionstock). Fetched
 * from https://pixabay.com/service/license-summary/.
 */
private val PIXABAY_CONTENT_LICENSE_NOTICE = """
Date fetched: 2026-05-19
Source: https://pixabay.com/service/license-summary/

PIXABAY CONTENT LICENSE

5. Content License granted to you for Content (other than CC0 Content).

Subject to the Prohibited Uses described below (which you agree and acknowledge
you are not entitled to engage in), when you download any Content that is not
CC0 Content from the Service, we grant you an irrevocable, worldwide, perpetual
(or as long as allowed by law), non-exclusive and royalty-free right to download,
use, copy, modify or adapt the Content for commercial or non-commercial purposes
('Content License'). The rights granted are non-exclusive, meaning that we may
also grant other users the same rights in the same Content. For the avoidance of
doubt, you do not obtain any rights in any other users' Communications.

You agree and acknowledge that the following items are "Prohibited Uses" and the
Content License which we grant to you is conditional on you not engaging in any
of the Prohibited Uses.

    You cannot sell or distribute the Content (either in digital or physical
    form) on a Standalone basis. This includes selling or distributing Content
    on a Standalone basis as an image, audio, video, NFT or other digital file
    (including through a stock media platform), as well as a print, wallpaper,
    poster or on merchandise or on other physical products.

    When we refer to "Standalone" we mean where no creative effort has been
    applied to the Content and it remains in substantially the same form as it
    exists on the Service. To help illustrate this, here are some examples:
        using the Content in its original form or solely using a filter,
        changing colors, resizing or cropping the Content remains Standalone use.
        using the Content with a combination of images, videos, audio files,
        other media, text, illustrations, background features and editing
        techniques is not Standalone use, so long as the combined effect is to
        make a "new" creative work.
    If Content depicts any trademarks, logos or brands (whether two- or three-
    dimensional), you cannot use that Content for commercial purposes in
    relation to goods and services, in particular not print that Content on
    merchandise or other physical products for sale.
    You cannot use Content in any immoral or illegal way, especially Content
    which features a recognisable person. You cannot use any Content on or in
    conjunction with anything pornographic, obscene, offensive (including but
    not limited to in relation to adult entertainment venues, escort services,
    drug use, dating services, in a way which portrays someone as suffering
    from, or medicating for, a physical or mental ailment), illegal, immoral,
    infringing, defamatory, hateful, threatening or libellous in nature, in a
    political context (such as the promotion, advertisement or endorsement of
    any party, candidate, or elected official or in connection with any
    political party or viewpoint) or in breach of any law, regulation or
    industry code, or in any way which infringes the rights of any person or
    entity.
    You cannot use Content in a misleading or deceptive way. You cannot use
    Content in a way that is misleading or deceptive, including without limit:
        by suggesting that any depicted person, brand, organisation or other
        third party endorses or is affiliated with you or your goods or
        services, unless permission has been granted; or
        by giving the impression that Content was created by you, or a person
        other than the intellectual property rights holder of the Content
        (including without limitation, by claiming or giving the impression
        that you hold ownership of, or exclusive rights to, the Content).
    You cannot use any of the Content as part of a trade-mark, design-mark,
    trade-name, business name or service mark.

In addition to the Prohibited Uses, please be aware that certain Content
(including CC0 Content) may be subject to additional intellectual property
rights (such as copyrights, trademarks, design rights), moral rights,
proprietary rights, property rights, privacy rights or similar. This includes
but is not limited to identifiable people, logos, brands of all kinds (whether
two- or three- dimensional), goods or services, buildings and architecture,
audio or video samples and organisations.

Before using any Content (including CC0 Content), you must consider whether you
require the consent of a third party or a license to use the Content. If your
use of the Content is for commercial purposes (e.g. in conjunction with the
sale or promotion of a product or service) then it is likely that you will need
consent or a license. Responsibility for determining whether permissions are
needed always rests solely and exclusively with you. We do not warrant that any
consents or licenses have been obtained in relation to any Content, and we
expressly disclaim any and all responsibility and liability in relation to
such matters.

6. Attribution.

You do not need to credit Pixabay or the contributor of Content when you use
it, but it is certainly appreciated when you do so — especially when the use
is of an editorial nature, where photo credits are more customary. You can
provide credit in the following format: "by [Contributor] via Pixabay".
""".trimIndent()

/**
 * Pexels Free License: verbatim terms from the Pexels license page, for the
 * Glass Vigil ambient's underlying
 * rain-on-glass clip (https://www.pexels.com/video/raindrops-flowing-on-glass-15161525/,
 * contributor Phil Desforges).
 *
 * Pexels Free License permits commercial use, modification, and embedding in
 * published applications. Attribution is not legally required but doctrinally
 * pinned (this file + extraNote + LicenseEntry sourceUrl). Vox Machina Secundus
 * does not sell the clip as an unaltered standalone product, does not imply
 * endorsement by Phil Desforges or Pexels, does not redistribute on other stock
 * or wallpaper platforms, and does not use the clip in a trade-mark/business
 * name — lawful under the stated terms.
 */
private val PEXELS_FREE_LICENSE_NOTICE = """
// fetched 2026-05-20 from https://www.pexels.com/license/

What is allowed?

All photos and videos on Pexels are free to use.

Attribution is not required. Giving credit to the photographer or Pexels is
not necessary but always appreciated.

You can modify the photos and videos from Pexels. Be creative and edit them
as you like.

What is not allowed?

Identifiable people may not appear in a bad light or in a way that is
offensive.

Don't sell unaltered copies of a photo or video, e.g. as a poster, print or
on a physical product without modifying it first.

Don't imply endorsement of your product by people or brands on the imagery.

Don't redistribute or sell the photos and videos on other stock photo or
wallpaper platforms.

Don't use the photos or videos as part of your trade-mark, design-mark,
trade-name, business name or service mark.
""".trimIndent()

/**
 * MusicBrainz data-source attribution notice.
 */
private val MUSICBRAINZ_ATTRIBUTION_NOTICE = """
MusicBrainz

MusicBrainz is an open music encyclopedia that collects music metadata and
makes it available to the public. Core MusicBrainz data is released under
the Creative Commons CC0 1.0 Universal Public Domain Dedication.

MusicBrainz's own data usage guidelines request attribution for
applications built on its data, and ask that use of the data not imply
endorsement by the MusicBrainz project or the MetaBrainz Foundation.

See https://musicbrainz.org/doc/MusicBrainz_API and
https://musicbrainz.org/doc/About/Data_License for the current terms.
""".trimIndent()

/**
 * Cover Art Archive data-source attribution notice.
 */
private val COVER_ART_ARCHIVE_ATTRIBUTION_NOTICE = """
Cover Art Archive

The Cover Art Archive is a joint project between the MetaBrainz Foundation
and the Internet Archive to allow fans to contribute cover art scans of
releases and provide those scans to the public — images are hosted on
Internet Archive infrastructure and served via a redirect from
coverartarchive.org.

Cover art images carry varying licenses set by their individual
contributors — there is no single blanket license covering all images in
the archive. Vox Machina does not assume any particular license for a
fetched image beyond respecting the rights its contributor has declared.

See https://coverartarchive.org/ for the current terms.
""".trimIndent()

/**
 * AcoustID data-source attribution notice.
 */
private val ACOUSTID_ATTRIBUTION_NOTICE = """
AcoustID

AcoustID is an audio identification web service based on the Chromaprint
acoustic fingerprinting library. Applications that query the AcoustID
service require a registered application API key and must comply with its
usage terms.

Vox Machina uses AcoustID's `/v2/lookup` endpoint for identification —
it sends a Chromaprint acoustic fingerprint of a track's audio (a compact
hash derived from the audio, not the audio itself) together with the
track's duration, and receives candidate MusicBrainz recording
identifiers in return.

Vox Machina also offers an optional contribution feature that calls
AcoustID's `/v2/submit` endpoint, which permanently and publicly
associates a fingerprint with a recording — a materially different act
than a read. This feature is disabled by default, requires a separate
explicit opt-in, and any contribution is attributed to your own AcoustID
account — entered by you and stored only on this device — never this
application's.

See https://acoustid.org/webservice for the current terms.
""".trimIndent()

/**
 * Discogs data-source attribution notice. Discogs' API Terms of Service
 * require the exact sentence carried in [LicenseEntry.extraNote] above; this
 * body is Vox Machina's own descriptive summary, same shape as
 * [ACOUSTID_ATTRIBUTION_NOTICE]/[MUSICBRAINZ_ATTRIBUTION_NOTICE].
 */
private val DISCOGS_ATTRIBUTION_NOTICE = """
Discogs

Discogs is an online database and marketplace for music releases, run by
Zink Media LLC. Applications that query the Discogs API require a
registered application Consumer Key/Secret and must comply with its API
Terms of Service.

Vox Machina uses Discogs' `/database/search` and `/releases`/`/masters`/
`/artists` read-only endpoints to look up release metadata (label, catalog
number, genre, and matched track details) for songs whose artist and album
tags already identify them — no audio and no acoustic fingerprint of any
kind is ever sent to Discogs.

This application uses Discogs' API but is not affiliated with, sponsored,
or endorsed by Discogs. Discogs is a trademark of Zink Media LLC.

See https://www.discogs.com/developers for the current terms.
""".trimIndent()

private val AUTOEQ_MIT_NOTICE = """
MIT License

Copyright (c) 2018 Jaakko Pasanen

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
""".trimIndent()

private val BS2B_MIT_NOTICE = """
MIT License

Copyright (c) 2005 Boris Mikhaylov

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
""".trimIndent()
