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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.components.StatusBadge
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.BadgeDspActive
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.ArtistSummary
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.HEADER_TOP_INSET_DP
import com.voxmachinaaudio.player.ui.util.INLINE_HEADER_DP
import com.voxmachinaaudio.player.ui.util.LUX_UNDERLINE_DP
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.OUTER_BOTTOM_PAD_DP
import com.voxmachinaaudio.player.ui.util.READOUT_LINE_GAP_DP
import com.voxmachinaaudio.player.ui.util.READOUT_MIN_DP
import com.voxmachinaaudio.player.ui.util.READOUT_TOP_SPACER_DP
import com.voxmachinaaudio.player.ui.util.TIMES_ROW_GAP_DP
import com.voxmachinaaudio.player.ui.util.TITLE_ARTIST_GAP_DP
import com.voxmachinaaudio.player.ui.util.ResolvedBudget
import com.voxmachinaaudio.player.ui.util.SYSTEM_INSET_DP_3BUTTON
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.resolveNowPlayingBudget
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.voxmachinaaudio.player.R

/**
 * Tablet-diagnostic carnage gallery — Pict Manifold successor spitball, pass 1.
 *
 * EVIDENTIARY ONLY, NOT FOR COMMIT. Renders today's portrait composables at
 * tablet-class window specs (800×1280 portrait, 1280×800 landscape) so the
 * broken state can be witnessed before any layout campaign is drafted. No
 * production code is touched; VoxDimensions still classifies these widths as
 * `Large` (its current ceiling), which is precisely the degeneracy on trial.
 *
 * Run: `./gradlew :app:validateDebugScreenshotTest` (read-only; these previews
 * have no reference images and will report as missing — the RENDERED actuals
 * under `app/build/outputs/screenshotTest-results/` are the deliverable).
 */
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported above), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move alone.

private const val TAB_P_W = 800
private const val TAB_P_H = 1280 - SYSTEM_INSET_DP_3BUTTON
private const val TAB_L_W = 1280
private const val TAB_L_H = 800 - SYSTEM_INSET_DP_3BUTTON

// ── Shared frame ─────────────────────────────────────────────────────────────

@Composable
private fun DiagnosticFrame(widthDp: Int, heightDp: Int, content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(modifier = Modifier.fillMaxSize().background(MatteBlack)) {
                content()
            }
        }
    }
}

// ── Fixtures ─────────────────────────────────────────────────────────────────

private val fakeSongs: List<Song> = buildList {
    val albums = listOf(
        Triple("Selected Ambient Works 85-92", "Aphex Twin", 101L),
        Triple("In a Silent Way", "Miles Davis", 102L),
        Triple("Spirit of Eden", "Talk Talk", 103L),
        Triple("Immunity", "Jon Hopkins", 104L),
        Triple("Vespertine", "Björk", 105L),
    )
    var id = 1L
    for ((album, artist, albumId) in albums) {
        repeat(5) { i ->
            add(
                Song(
                    id = id,
                    title = "$album — Movement ${i + 1}",
                    artist = artist,
                    album = album,
                    albumId = albumId,
                    durationMs = 187_000L + i * 41_000L,
                    uri = "content://media/audio/$id",
                    albumArtUri = null,
                    folderPath = "/Music/$artist/$album",
                    dateAdded = 1_700_000_000L + id,
                    bitDepth = if (i % 2 == 0) 24 else 16,
                    sampleRate = if (i % 3 == 0) 96_000 else 44_100,
                ),
            )
            id++
        }
    }
}

private val fakeArtists: List<ArtistSummary> =
    fakeSongs.groupBy { it.artist }.map { (name, songs) ->
        ArtistSummary(name = name, trackCount = songs.size, albumCount = 1)
    }

private val fakeAlbums: List<AlbumSummary> =
    fakeSongs.groupBy { it.albumId }.map { (albumId, songs) ->
        AlbumSummary(
            albumName = songs.first().album,
            albumId = albumId,
            artistName = songs.first().artist,
            albumArtUri = null,
            trackCount = songs.size,
            totalDurationMs = songs.sumOf { it.durationMs },
            year = 1992,
        )
    }

private val fakeEqConfig = EqConfiguration(
    mode = EqMode.GRAPHIC,
    bands = listOf(31.25f, 62.5f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        .mapIndexed { i, hz ->
            BiquadBand(frequency = hz, gainDb = ((i % 5) - 2).toFloat(), q = 1.41f, type = FilterType.PEAK)
        },
    enabled = true,
)

// ── LibraryScreen — Tracks ───────────────────────────────────────────────────

@Composable
private fun LibraryDiagnostic(widthDp: Int, heightDp: Int, viewMode: LibraryViewMode) {
    DiagnosticFrame(widthDp, heightDp) {
        LibraryScreen(
            songs = fakeSongs,
            libraryFeedSongs = fakeSongs,
            currentPlayingUri = fakeSongs[3].uri,
            sortMode = SortMode.TITLE,
            onSortModeChanged = {},
            onSongTap = { _, _ -> },
            onSongLongPress = {},
            onPlayAll = {},
            onShuffleAll = {},
            libraryScanCompleted = true,
            viewMode = viewMode,
            artists = fakeArtists,
            albumArtists = fakeArtists,
            albums = fakeAlbums,
            tracksUiModel = TracksUiModel(
                items = buildLibraryItems(fakeSongs, SortMode.TITLE),
                sortedSongs = fakeSongs,
            ),
        )
    }
}

@PreviewTest
@Preview(name = "Carnage — Library Tracks — Tablet Portrait 800×1280", widthDp = TAB_P_W, heightDp = TAB_P_H)
@Composable
private fun CarnageLibraryTracksTabletPortrait() {
    LibraryDiagnostic(TAB_P_W, 1280, LibraryViewMode.TRACKS)
}

@PreviewTest
@Preview(name = "Carnage — Library Tracks — Tablet Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CarnageLibraryTracksTabletLandscape() {
    LibraryDiagnostic(TAB_L_W, 800, LibraryViewMode.TRACKS)
}

@PreviewTest
@Preview(name = "Carnage — Library Albums — Tablet Portrait 800×1280", widthDp = TAB_P_W, heightDp = TAB_P_H)
@Composable
private fun CarnageLibraryAlbumsTabletPortrait() {
    LibraryDiagnostic(TAB_P_W, 1280, LibraryViewMode.ALBUMS)
}

@PreviewTest
@Preview(name = "Carnage — Library Albums — Tablet Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CarnageLibraryAlbumsTabletLandscape() {
    LibraryDiagnostic(TAB_L_W, 800, LibraryViewMode.ALBUMS)
}

// ── DspScreen hosting EqScreen ───────────────────────────────────────────────

@Composable
private fun DspEqDiagnostic(widthDp: Int, heightDp: Int) {
    DiagnosticFrame(widthDp, heightDp) {
        DspScreen(
            selectedTab = 0,
            onTabSelected = {},
            eqContent = {
                EqScreen(
                    config = fakeEqConfig,
                    isBitPerfect = false,
                    presets = emptyList(),
                    onConfigChanged = { _, _ -> },
                    onSavePreset = {},
                    onDeletePreset = { _, _ -> },
                    onRenamePreset = { _, _, _ -> },
                    sampleRateHz = 48_000,
                )
            },
            benedictionContent = {},
            crossfeedContent = {},
            resamplerContent = {},
            convolverContent = {},
        )
    }
}

@PreviewTest
@Preview(name = "Carnage — DSP EQ — Tablet Portrait 800×1280", widthDp = TAB_P_W, heightDp = TAB_P_H)
@Composable
private fun CarnageDspEqTabletPortrait() {
    DspEqDiagnostic(TAB_P_W, 1280)
}

@PreviewTest
@Preview(name = "Carnage — DSP EQ — Tablet Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CarnageDspEqTabletLandscape() {
    DspEqDiagnostic(TAB_L_W, 800)
}

// ── CodexScreen ──────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Carnage — Codex — Tablet Portrait 800×1280", widthDp = TAB_P_W, heightDp = TAB_P_H)
@Composable
private fun CarnageCodexTabletPortrait() {
    DiagnosticFrame(TAB_P_W, 1280) { CodexScreen(onBack = {}) }
}

@PreviewTest
@Preview(name = "Carnage — Codex — Tablet Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CarnageCodexTabletLandscape() {
    DiagnosticFrame(TAB_L_W, 800) { CodexScreen(onBack = {}) }
}

// ── SettingsScreen ───────────────────────────────────────────────────────────

@Composable
private fun SettingsDiagnostic(widthDp: Int, heightDp: Int) {
    DiagnosticFrame(widthDp, heightDp) {
        SettingsScreen(
            sessionPolicy = null,
            currentPolicy = FidelityPolicy.BIT_PERFECT,
            onPolicyChanged = {},
            keepScreenOn = false,
            onKeepScreenOnChanged = {},
            device = null,
            witnessedModels = emptySet(),
            flourishTrigger = 0,
            isBatteryOptimized = true,
            onRequestBatteryExemption = null,
            onAdvancedDiagnosticsTap = {},
            onArtificersAnnexTap = {},
            onCodexTap = {},
            onLegalTap = {},
            onLibraryManagementTap = {},
            onForgeConnectTap = {},
            onRescanLibrary = {},
            onRefreshLibrary = {},
            autoPlayOnConnect = false,
            onAutoPlayChanged = {},
            digitalVolumeEnabled = false,
            onDigitalVolumeEnabledChanged = {},
            positionMs = MutableStateFlow(0L),
            durationMs = MutableStateFlow(0L),
            isSessionActive = MutableStateFlow(false),
            digitalVolumeLevel = 80,
            onDigitalVolumeLevelChanged = {},
            channelBalanceLeftDb = 0f,
            channelBalanceRightDb = 0f,
            onChannelBalanceChanged = { _, _ -> },
            replayGainEnabled = false,
            onReplayGainEnabledChanged = {},
            rgSink = RgSink.DISABLED,
            onRgSinkChanged = {},
            hvcPresent = true,
            hvcVolumeDb = -20f,
            onHvcVolumeDbChanged = {},
            hvcBalanceLeftDb = 0f,
            hvcBalanceRightDb = 0f,
            onHvcBalanceChanged = { _, _ -> },
            hvcCapabilitySupportsHardwareBalance = true,
        )
    }
}

@PreviewTest
@Preview(name = "Carnage — Settings — Tablet Portrait 800×1280", widthDp = TAB_P_W, heightDp = TAB_P_H)
@Composable
private fun CarnageSettingsTabletPortrait() {
    SettingsDiagnostic(TAB_P_W, 1280)
}

@PreviewTest
@Preview(name = "Carnage — Settings — Tablet Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CarnageSettingsTabletLandscape() {
    SettingsDiagnostic(TAB_L_W, 800)
}

// ═══════════════════════════════════════════════════════════════════════════════
// PROPOSED — Pict Manifold successor, Library two-pane landscape (design mockup)
//
// Regent-settled shape (2026-07-11): landscape list-detail. LEFT pane = today's
// LibraryScreen verbatim; RIGHT pane = a NowPlaying *projection* (artwork-anchored
// detail with title/artist, fidelity badge, scrubber, transport cluster).
//
// DESIGN MOCKUP, NOT PRODUCTION. The right pane is a faithful static stand-in for
// the real NowPlayingScreen (which is ViewModel-locked and not previewable); it
// mirrors the aesthetic, not the live Kindled-Cog animation. VoxDimensions still
// classifies the full 1280dp window as `Large` (no orientation/tablet axis yet),
// so the panes inherit Large sizing — the split is compositional only. This is a
// picture to judge the shape against, ahead of any campaign draft.
// ═══════════════════════════════════════════════════════════════════════════════

private val MockDivider = Color(0xFF2A2A2A)

// Play-cluster sizes now come from resolveNowPlayingBudget's ResolvedBudget (Rite of
// the Raised Throne, Gate 1) — see CogPlayButton. Skip-icon size remains a static
// per-mockup constant (skip controls never scale per §IX.b invariant 3).
private val SkipIconSize = 38.dp

/**
 * Faithful static projection of the NowPlaying detail for the right pane.
 *
 * Mirrors the production screen exactly where it can: real Material transport
 * icons at [SkipIconSize] (still a static per-bucket size; see [CogPlayButton] for the
 * play-cluster sizes, which now come from [resolveNowPlayingBudget]), the Canvas-drawn
 * 12-tooth cog play button (static, notch-0 cool-stone — [NowPlayingScreen]
 * TransportControls), the amber "BIT PERFECT" text badge ([BadgeBitPerfect], not a
 * filled pill), and [WarmWhiteAccent] for the scrubber fill. The live cog rotation /
 * Kindle corona / spark systems are omitted (static mock); geometry and color are
 * faithful. No wordmark — the right pane is a detail surface, not a screen root
 * (Regent 2026-07-11).
 *
 * **Rite of the Raised Throne, Gate 1 (campaign §5, "would go silently stale"
 * Juris P1 finding):** this mockup used to hand-mirror `Large`-bucket play-cluster
 * sizes and a hardcoded `0.82f` artwork fraction, never calling the real budget —
 * it would have drifted invisibly from production as this rite's Levers A/B
 * landed. It now wraps its own `BoxWithConstraints` (mirroring
 * `NowPlayingScreen`'s own wire-up) and calls [resolveNowPlayingBudget] against
 * its own measured pane canvas, `embedded = false` (this mockup predates the real
 * two-pane `PaneScopedDimensions` mechanism — see the file KDoc's "compositional
 * only" note — so it does not model F5's structural exclusion; it is a design
 * spitball, not production). The golden for this composable changes as a direct
 * result (expected — see the campaign report for the before/after art size).
 */
@Composable
private fun NowPlayingProjection(song: Song, modifier: Modifier = Modifier) {
    val voxDims = LocalVoxDimensions.current
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val canvasHeightDp = maxHeight.value
        val contentWidthDp = maxWidth.value - 2f * voxDims.horizontalPadding.value
        // The text heights are MEASURED the way the screen measures them.
        val text = rememberMirrorTextHeights(voxDims, contentWidthDp)
        val resolved = resolveNowPlayingBudget(
            canvasHeightDp = canvasHeightDp,
            contentWidthDp = contentWidthDp,
            dims = voxDims,
            text = text,
            embedded = false,
        )
        NowPlayingProjectionContent(song = song, resolved = resolved)
    }
}

@Composable
private fun NowPlayingProjectionContent(song: Song, resolved: ResolvedBudget) {
    val voxDims = LocalVoxDimensions.current
    val contentMargin = Modifier.padding(horizontal = voxDims.horizontalPadding)
    // The bottom-anchored model of the screen: the column pads the top inset and the
    // bottom pad with no sides; the cover is pinned under the (here blank: the pane has no wordmark) header
    // strip the budget reserves; the art gap is the minimum to the title; a weighted spacer takes the slack so the
    // title block sits on the seek bar; the seek bar, times and transport keep the budget's spacers.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = HEADER_TOP_INSET_DP.dp, bottom = OUTER_BOTTOM_PAD_DP.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height((INLINE_HEADER_DP + LUX_UNDERLINE_DP).dp + resolved.artGap))
        Column(modifier = Modifier.weight(1f).fillMaxWidth().then(contentMargin), horizontalAlignment = Alignment.CenterHorizontally) {
            // Artwork — the visual anchor. RESOLVED fraction,
            // not the old hardcoded 0.82f.
            Box(
                modifier = Modifier
                    .fillMaxWidth(resolved.artworkFraction)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF242424))
                    .border(1.dp, Color(0xFF333333), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text("♪", color = Color(0xFF3C3C3C), fontSize = 72.sp)
            }

            Spacer(Modifier.height(resolved.artGap))
            Spacer(Modifier.weight(1f))

            Text(
                song.title,
                style = nowPlayingTitleStyle(MaterialTheme.typography, voxDims),
                color = WarmWhiteAccent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(TITLE_ARTIST_GAP_DP.dp))
            Text(
                song.artist,
                style = nowPlayingArtistStyle(MaterialTheme.typography, voxDims),
                color = SoftWhite.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // The readout: source provenance line (muted metadata) + fidelity badge (colored text, not a pill),
            // at its 44dp minimum.
            Column(Modifier.fillMaxWidth().heightIn(min = READOUT_MIN_DP.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(READOUT_TOP_SPACER_DP.dp))
                val khz = (song.sampleRate ?: 44100) / 1000
                Text(
                    "FLAC · ${song.bitDepth ?: 16}-bit · $khz kHz",
                    style = MaterialTheme.typography.labelSmall,
                    color = SoftWhite.copy(alpha = 0.5f),
                )
                Spacer(Modifier.height(READOUT_LINE_GAP_DP.dp))
                Text(
                    "BIT PERFECT",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = BadgeBitPerfect,
                )
            }
        }

        Spacer(Modifier.height(resolved.spacerXs))

        // Scrubber + times
        Box(contentMargin.fillMaxWidth().height(resolved.scrubberHeight), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(SoftWhite.copy(alpha = 0.18f))) {
                Box(Modifier.fillMaxWidth(0.42f).fillMaxHeight().background(WarmWhiteAccent))
            }
        }
        Spacer(Modifier.height(TIMES_ROW_GAP_DP.dp))
        Row(contentMargin.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("1:37", style = nowPlayingTimesStyle(MaterialTheme.typography), color = SoftWhite.copy(alpha = 0.5f))
            Text("−2:31", style = nowPlayingTimesStyle(MaterialTheme.typography), color = SoftWhite.copy(alpha = 0.5f))
        }

        Spacer(Modifier.height(resolved.spacerXs))

        // Transport cluster — faithful: shuffle · prev · cog-play · next · repeat.
        Row(
            modifier = contentMargin.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(ImageVector.vectorResource(R.drawable.ic_transport_shuffle), "Shuffle",
                    tint = SoftWhite.copy(alpha = 0.35f), modifier = Modifier.size(SkipIconSize))
            }
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(ImageVector.vectorResource(R.drawable.ic_transport_skip_previous), "Previous",
                    tint = WarmWhiteAccent, modifier = Modifier.size(SkipIconSize))
            }
            CogPlayButton(resolved)
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(ImageVector.vectorResource(R.drawable.ic_transport_skip_next), "Next",
                    tint = WarmWhiteAccent, modifier = Modifier.size(SkipIconSize))
            }
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(ImageVector.vectorResource(R.drawable.ic_transport_repeat), "Repeat",
                    tint = SoftWhite.copy(alpha = 0.35f), modifier = Modifier.size(SkipIconSize))
            }
        }

        Spacer(Modifier.height(resolved.spacerXs))
    }
}

/**
 * Static reproduction of the production cog play button ([NowPlayingScreen]
 * TransportControls): inner ring, 12-tooth cog silhouette (cool-stone, notch 0),
 * a stationary progress-ring arc, and the central play body + glyph. Geometry
 * matches the source (innerR = outerR·0.88, 12 teeth, halfTooth = toothArc·0.35).
 *
 * Rite of the Raised Throne, Gate 1: sizes now come from the [ResolvedBudget]
 * [resolveNowPlayingBudget] resolves for this pane's own measured canvas
 * (Lever A may co-scale them), not the hand-mirrored `Large`-bucket constants
 * this file used to carry as top-level `val`s.
 */
@Composable
private fun CogPlayButton(resolved: ResolvedBudget) {
    Box(modifier = Modifier.size(resolved.playButtonSize), contentAlignment = Alignment.Center) {
        // Inner ring — faint structural detail.
        Box(Modifier.size(resolved.innerRingSize).border(1.dp, WarmWhiteAccent.copy(alpha = 0.15f), CircleShape))
        // Cog ornament — 12 teeth, cool-stone silhouette.
        Canvas(Modifier.size(resolved.cogOrnamentSize)) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val outerR = size.minDimension / 2f
            val innerR = outerR * 0.88f
            val teeth = 12
            val toothArc = (Math.PI.toFloat() * 2f) / teeth
            val halfTooth = toothArc * 0.35f
            val path = Path()
            for (i in 0 until teeth) {
                val angle = i * toothArc
                val r0a = angle - halfTooth
                val t0a = angle - halfTooth * 0.6f
                val t0b = angle + halfTooth * 0.6f
                val r0b = angle + halfTooth
                if (i == 0) path.moveTo(cx + innerR * cos(r0a), cy + innerR * sin(r0a))
                else path.lineTo(cx + innerR * cos(r0a), cy + innerR * sin(r0a))
                path.lineTo(cx + outerR * cos(t0a), cy + outerR * sin(t0a))
                path.lineTo(cx + outerR * cos(t0b), cy + outerR * sin(t0b))
                path.lineTo(cx + innerR * cos(r0b), cy + innerR * sin(r0b))
            }
            path.close()
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.10f))
            drawCircle(Color.Black, radius = innerR * 0.92f, center = center)
        }
        // Progress ring — stationary gauge arc from 12 o'clock.
        Canvas(Modifier.size(resolved.progressRingSize)) {
            val ringRadius = size.minDimension / 2f - 0.5.dp.toPx()
            drawArc(
                color = WarmWhiteAccent.copy(alpha = 0.40f),
                startAngle = -90f,
                sweepAngle = 0.42f * 360f,
                useCenter = false,
                topLeft = Offset(center.x - ringRadius, center.y - ringRadius),
                size = Size(ringRadius * 2f, ringRadius * 2f),
                style = Stroke(width = 1.dp.toPx()),
            )
        }
        // Button body + play glyph.
        Box(
            modifier = Modifier
                .size(resolved.innerRingSize - 2.dp)
                .clip(CircleShape)
                .background(WarmWhiteAccent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(ImageVector.vectorResource(R.drawable.ic_transport_play), "Play",
                tint = WarmWhiteAccent, modifier = Modifier.size(resolved.playIconSize))
        }
    }
}

/**
 * The proposed two-pane: LibraryScreen (left, ~0.56) | divider | NowPlaying
 * projection (right, ~0.44). Split fraction is a first proposal to tune.
 */
@Composable
private fun LibraryTwoPaneProposed(widthDp: Int, heightDp: Int, viewMode: LibraryViewMode) {
    DiagnosticFrame(widthDp, heightDp) {
        Row(Modifier.fillMaxSize()) {
            // LEFT — today's Library, verbatim
            Box(Modifier.weight(0.56f).fillMaxHeight()) {
                LibraryScreen(
                    songs = fakeSongs,
                    libraryFeedSongs = fakeSongs,
                    currentPlayingUri = fakeSongs[3].uri,
                    sortMode = SortMode.TITLE,
                    onSortModeChanged = {},
                    onSongTap = { _, _ -> },
                    onSongLongPress = {},
                    onPlayAll = {},
                    onShuffleAll = {},
                    libraryScanCompleted = true,
                    viewMode = viewMode,
                    artists = fakeArtists,
                    albumArtists = fakeArtists,
                    albums = fakeAlbums,
                    tracksUiModel = TracksUiModel(
                        items = buildLibraryItems(fakeSongs, SortMode.TITLE),
                        sortedSongs = fakeSongs,
                    ),
                )
            }
            // Divider seam
            Box(Modifier.width(1.dp).fillMaxHeight().background(MockDivider))
            // RIGHT — NowPlaying projection of the currently-playing track
            Box(Modifier.weight(0.44f).fillMaxHeight()) {
                NowPlayingProjection(song = fakeSongs[3])
            }
        }
    }
}

@PreviewTest
@Preview(name = "Proposed — Library Albums Two-Pane — Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ProposedLibraryAlbumsTwoPaneLandscape() {
    LibraryTwoPaneProposed(TAB_L_W, 800, LibraryViewMode.ALBUMS)
}

@PreviewTest
@Preview(name = "Proposed — Library Tracks Two-Pane — Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ProposedLibraryTracksTwoPaneLandscape() {
    LibraryTwoPaneProposed(TAB_L_W, 800, LibraryViewMode.TRACKS)
}

// ═══════════════════════════════════════════════════════════════════════════════
// PROPOSED — DSP / EQ two-pane landscape (design mockup)
//
// Regent-settled shape (2026-07-11): DSP is the deliberate exception to the
// "player on the right" rule — here the RIGHT pane is the VISUALIZER.
//   LEFT pane (control desk): the per-band controls as a single scrolling column —
//     Graphic → horizontal gain sliders; PEQ → band parameter cards (freq/gain/Q/type).
//   RIGHT pane (visualizer): the Graphic/PEQ mode toggle + band-count selector moved
//     to a strip ABOVE the curve (frees the left pane for sliders), then the live
//     frequency-response curve, then preamp + DSP-ACTIVE/HDR status badges.
// Column count in the left desk is ONE (narrow pane makes single-column sliders
// grabbable); band count only changes how far the desk scrolls. DESIGN MOCKUP.
// ═══════════════════════════════════════════════════════════════════════════════

private data class GBand(val label: String, val gainDb: Float)
private data class PBand(val freq: String, val gainDb: Float, val q: String, val type: String)

private val graphic31: List<GBand> = run {
    val labels = listOf(
        "20", "25", "31", "40", "50", "63", "80", "100", "125", "160", "200",
        "250", "315", "400", "500", "630", "800", "1k", "1.25k", "1.6k", "2k",
        "2.5k", "3.15k", "4k", "5k", "6.3k", "8k", "10k", "12.5k", "16k", "20k",
    )
    labels.mapIndexed { i, l -> GBand("$l Hz", (sin(i * 0.5f) * 6f)) }
}

private val peq7: List<PBand> = listOf(
    PBand("32 Hz", 3.0f, "0.71", "LOW SHELF"),
    PBand("120 Hz", -2.5f, "1.40", "PEAK"),
    PBand("450 Hz", 1.5f, "2.00", "PEAK"),
    PBand("1.2 kHz", -4.0f, "1.00", "PEAK"),
    PBand("3.5 kHz", 2.0f, "1.80", "PEAK"),
    PBand("8 kHz", 4.0f, "0.71", "HIGH SHELF"),
    PBand("12 kHz", -1.0f, "2.50", "NOTCH"),
)

private fun fmtDb(g: Float): String = (if (g >= 0f) "+" else "") + ((g * 10).roundToInt() / 10.0).toString()

@Composable
private fun DspEqTwoPane(mode: EqMode) {
    DiagnosticFrame(TAB_L_W, 800) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
            // Header + lux underline
            Text("+ DIGITAL SIGNAL PROCESSING +",
                color = WarmWhiteAccent, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(3.dp))
            Box(Modifier.align(Alignment.CenterHorizontally).fillMaxWidth(0.22f).height(1.dp)
                .background(Color(0xFF555555)))
            Spacer(Modifier.height(10.dp))

            // Section tabs (DSP module switcher)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTab("Equalizer", selected = true, Modifier.weight(1f))
                SectionTab("Crossfeed", selected = false, Modifier.weight(1f))
                SectionTab("Resampler", selected = false, Modifier.weight(1f))
                SectionTab("Convolver", selected = false, Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))

            Row(Modifier.fillMaxWidth().weight(1f)) {
                // ── LEFT — control desk ──
                Box(Modifier.weight(0.42f).fillMaxHeight()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        Text(
                            if (mode == EqMode.GRAPHIC) "GAIN STAGING · 31 BANDS" else "BANDS · PARAMETRIC",
                            style = MaterialTheme.typography.labelMedium,
                            color = SoftWhite.copy(alpha = 0.55f),
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        if (mode == EqMode.GRAPHIC) {
                            graphic31.forEach { GraphicSliderRow(it) }
                        } else {
                            peq7.forEachIndexed { i, b -> PeqBandCard(i + 1, b) }
                        }
                    }
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(MockDivider))
                // ── RIGHT — moved-up control zone, then a capped visualizer ──
                Column(Modifier.weight(0.58f).fillMaxHeight().padding(start = 16.dp)) {
                    // Row 1 — mode toggle (spelled out) + Presets button.
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SegToggle("GRAPHIC", mode == EqMode.GRAPHIC)
                        Spacer(Modifier.width(8.dp))
                        SegToggle("PARAMETRIC", mode == EqMode.PARAMETRIC)
                        Spacer(Modifier.weight(1f))
                        PresetsButton()
                    }
                    Spacer(Modifier.height(12.dp))
                    // Row 2 — tappable band-count pills (both modes).
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("BANDS", style = MaterialTheme.typography.labelSmall,
                            color = SoftWhite.copy(alpha = 0.45f), modifier = Modifier.padding(end = 10.dp))
                        val selectedCount = if (mode == EqMode.GRAPHIC) "31" else "7"
                        listOf("5", "7", "10", "15", "31").forEach { n ->
                            CountPill(n, selected = n == selectedCount)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    // Visualizer — capped so the controls above keep their room.
                    EqCurvePanel(mode, Modifier.fillMaxWidth().height(300.dp))
                    Spacer(Modifier.height(16.dp))
                    // Preamp
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Preamp", style = MaterialTheme.typography.labelMedium,
                            color = SoftWhite.copy(alpha = 0.7f), modifier = Modifier.width(64.dp))
                        Box(Modifier.weight(1f).height(20.dp), contentAlignment = Alignment.CenterStart) {
                            Box(Modifier.fillMaxWidth().height(2.dp).align(Alignment.Center)
                                .background(SoftWhite.copy(alpha = 0.15f)))
                            Box(Modifier.fillMaxWidth(0.5f).align(Alignment.Center)) {
                                Box(Modifier.align(Alignment.CenterEnd).size(11.dp).clip(CircleShape)
                                    .background(WarmWhiteAccent))
                            }
                        }
                        Text("0.0 dB", style = MaterialTheme.typography.labelSmall,
                            color = SoftWhite.copy(alpha = 0.7f), modifier = Modifier.width(52.dp),
                            textAlign = TextAlign.End)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        StatusBadge("DSP ACTIVE", BadgeDspActive)
                        Spacer(Modifier.width(10.dp))
                        StatusBadge("HDR \u22124.0", WarmWhiteAccent)
                    }
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SectionTab(label: String, selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF1E1E1E) else Color.Transparent)
            .border(1.dp, if (selected) WarmWhiteAccent.copy(alpha = 0.3f) else Color(0xFF2E2E2E),
                RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = if (selected) WarmWhiteAccent else SoftWhite.copy(alpha = 0.5f))
    }
}

@Composable
private fun SegToggle(label: String, selected: Boolean) {
    Box(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) WarmWhiteAccent.copy(alpha = 0.14f) else Color.Transparent)
            .border(1.dp, if (selected) WarmWhiteAccent.copy(alpha = 0.45f) else Color(0xFF2E2E2E),
                RoundedCornerShape(8.dp))
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) WarmWhiteAccent else SoftWhite.copy(alpha = 0.5f))
    }
}

@Composable
private fun PresetsButton() {
    Box(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, WarmWhiteAccent.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("Presets  ▾", style = MaterialTheme.typography.labelMedium, color = WarmWhiteAccent)
    }
}

@Composable
private fun CountPill(n: String, selected: Boolean) {
    Box(
        modifier = Modifier
            .padding(end = 8.dp)
            .size(width = 46.dp, height = 34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) WarmWhiteAccent.copy(alpha = 0.14f) else Color.Transparent)
            .border(1.dp, if (selected) WarmWhiteAccent.copy(alpha = 0.4f) else Color(0xFF2E2E2E),
                RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(n, style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) WarmWhiteAccent else SoftWhite.copy(alpha = 0.55f))
    }
}

@Composable
private fun GraphicSliderRow(band: GBand) {
    val fraction = ((band.gainDb + 12f) / 24f).coerceIn(0f, 1f)
    Row(
        modifier = Modifier.fillMaxWidth().height(30.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(band.label, style = MaterialTheme.typography.labelSmall,
            color = SoftWhite.copy(alpha = 0.6f), modifier = Modifier.width(52.dp))
        Box(Modifier.weight(1f).height(20.dp), contentAlignment = Alignment.CenterStart) {
            Box(Modifier.fillMaxWidth().height(2.dp).align(Alignment.Center)
                .background(SoftWhite.copy(alpha = 0.15f)))
            Box(Modifier.fillMaxWidth(fraction).height(2.dp).align(Alignment.CenterStart)
                .background(WarmWhiteAccent.copy(alpha = 0.8f)))
            Box(Modifier.fillMaxWidth(fraction)) {
                Box(Modifier.align(Alignment.CenterEnd).size(10.dp).clip(CircleShape)
                    .background(WarmWhiteAccent))
            }
        }
        Text(fmtDb(band.gainDb), style = MaterialTheme.typography.labelSmall,
            color = SoftWhite.copy(alpha = 0.7f), modifier = Modifier.width(40.dp),
            textAlign = TextAlign.End)
    }
}

@Composable
private fun PeqBandCard(index: Int, band: PBand) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF141414))
            .border(1.dp, Color(0xFF262626), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("BAND $index", style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold, color = WarmWhiteAccent)
            Text(band.type, style = MaterialTheme.typography.labelSmall,
                color = SoftWhite.copy(alpha = 0.5f))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ParamCell("FREQ", band.freq)
            ParamCell("GAIN", "${fmtDb(band.gainDb)} dB")
            ParamCell("Q", band.q)
        }
    }
}

@Composable
private fun ParamCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 9.sp, color = SoftWhite.copy(alpha = 0.4f))
        Spacer(Modifier.height(2.dp))
        Text(value, style = MaterialTheme.typography.labelMedium, color = Color.White)
    }
}

@Composable
private fun EqCurvePanel(mode: EqMode, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0C0C0C))
            .border(1.dp, Color(0xFF222222), RoundedCornerShape(8.dp)),
    ) {
        Text("+12 dB", style = MaterialTheme.typography.labelSmall, color = SoftWhite.copy(alpha = 0.3f),
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp))
        Text("-12 dB", style = MaterialTheme.typography.labelSmall, color = SoftWhite.copy(alpha = 0.3f),
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp))
        Canvas(Modifier.fillMaxSize().padding(12.dp)) {
            val w = size.width
            val h = size.height
            // Zero line
            drawLine(SoftWhite.copy(alpha = 0.12f), Offset(0f, h / 2f), Offset(w, h / 2f), 1f)
            val gains = if (mode == EqMode.GRAPHIC) graphic31.map { it.gainDb }
            else peq7.map { it.gainDb }
            val path = Path()
            gains.forEachIndexed { i, g ->
                val x = w * i / (gains.size - 1)
                val y = h / 2f - (g / 12f) * (h / 2f) * 0.9f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.9f), style = Stroke(width = 2f))
            // Band points
            gains.forEachIndexed { i, g ->
                val x = w * i / (gains.size - 1)
                val y = h / 2f - (g / 12f) * (h / 2f) * 0.9f
                drawCircle(WarmWhiteAccent.copy(alpha = 0.5f), radius = 2.5f, center = Offset(x, y))
            }
        }
    }
}

@PreviewTest
@Preview(name = "Proposed — DSP Graphic 31-band Two-Pane — Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ProposedDspGraphicTwoPaneLandscape() {
    DspEqTwoPane(EqMode.GRAPHIC)
}

@PreviewTest
@Preview(name = "Proposed — DSP PEQ Two-Pane — Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ProposedDspPeqTwoPaneLandscape() {
    DspEqTwoPane(EqMode.PARAMETRIC)
}

// ═══════════════════════════════════════════════════════════════════════════════
// PROPOSED — Playlists two-pane landscape (S3, TRUE list-detail — REAL screens)
//
// Regent-settled shape (2026-07-11): true list-detail, no player. Left = the REAL
// PlaylistListScreen; right = the REAL PlaylistDetailScreen of the auto-selected
// (first) playlist. Both reused verbatim with fixtures — NOT lookalikes.
// ═══════════════════════════════════════════════════════════════════════════════

private val fakePlaylists: List<PlaylistRepository.Playlist> = listOf(
    PlaylistRepository.Playlist(
        id = "pl-late-night", name = "Late Night",
        entries = fakeSongs.take(6).map { PlaylistRepository.PlaylistEntry.Resolved(it.id) },
    ),
    PlaylistRepository.Playlist(
        id = "pl-focus", name = "Focus",
        entries = fakeSongs.drop(6).take(5).map { PlaylistRepository.PlaylistEntry.Resolved(it.id) },
    ),
    PlaylistRepository.Playlist(
        id = "pl-vinyl", name = "Vinyl Sundays",
        entries = fakeSongs.drop(11).take(8).map { PlaylistRepository.PlaylistEntry.Resolved(it.id) },
    ),
)

@Composable
private fun PlaylistsTwoPane() {
    DiagnosticFrame(TAB_L_W, 800) {
        Row(Modifier.fillMaxSize()) {
            // LEFT — the real playlist list
            Box(Modifier.weight(0.50f).fillMaxHeight()) {
                PlaylistListScreen(
                    hasDac = true,
                    deviceName = "UGREEN CM720",
                    bitPerfectTracks = fakeSongs.filter { (it.bitDepth ?: 16) >= 24 },
                    scanProgress = null,
                    manualPlaylists = fakePlaylists,
                    allSongs = fakeSongs,
                    onPopulateBitPerfect = {},
                    onClearBitPerfect = {},
                    onBitPerfectTap = {},
                    onManualPlaylistTap = {},
                    onCreatePlaylist = {},
                )
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(MockDivider))
            // RIGHT — the real detail of the auto-selected (first) playlist
            Box(Modifier.weight(0.50f).fillMaxHeight()) {
                val selected = fakePlaylists[0]
                val selectedSongs = fakeSongs.filter { it.id in selected.songIds }
                PlaylistDetailScreen(
                    playlistName = selected.name,
                    songs = selectedSongs,
                    currentPlayingUri = selectedSongs.getOrNull(1)?.uri,
                    onSongTap = { _, _ -> },
                    onPlayAll = {},
                    onShuffleAll = {},
                    entryOrder = selected.songIds,
                )
            }
        }
    }
}

/**
 * TA1: Renders the real PlaylistListScreen (left) beside the real PlaylistDetailScreen of the first manual
 *   playlist (right) at 1280×800, the detail given no rename, cleanup or extra overflow handler.
 * TA2: On a landscape tablet the Playlists tab shows the list and the chosen playlist side by side, and a
 *   detail that offers nothing in its menu shows no menu button at all.
 * TA3: Preserves the Twin Naves list-detail shape (Regent, 2026-07-11) and the Rooted Scroll G2 rule
 *   `detailOverflowHasItems` (a page whose overflow would be empty shows no menu button, never an empty
 *   menu). The detail's kebab is ABSENT from this golden because this mock passes no menu handler; it
 *   is not lost. That is the lawful G2 golden change (§9, G2 CLOSED). Catches a layout change in either
 *   pane, and the mutation that draws the kebab whatever the menu holds.
 */
@PreviewTest
@Preview(name = "Proposed — Playlists Two-Pane — Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ProposedPlaylistsTwoPaneLandscape() {
    PlaylistsTwoPane()
}

// ═══════════════════════════════════════════════════════════════════════════════
// PROPOSED — O1: spiced full-width landscape NowPlaying (main tab, standalone)
//
// The wide layout the width-adaptive NowPlayingScreen renders when it owns the whole
// 1280dp (NOT the embedded pane). Big artwork anchor left; controls + an ALWAYS-VISIBLE
// queue rail right — the "bells & whistles given room" (the queue is a hidden rail in
// portrait). Wordmark KEPT (this is a screen root, unlike the embedded S1 pane).
// DESIGN MOCK — NowPlaying is ViewModel-locked and not previewable; faithful projection
// (real cog geometry, Material transport icons, amber BIT PERFECT, WarmWhiteAccent).
// ═══════════════════════════════════════════════════════════════════════════════

private fun fmtDur(ms: Long): String {
    val totalSec = (ms / 1000).toInt()
    return "${totalSec / 60}:${(totalSec % 60).toString().padStart(2, '0')}"
}

/**
 * Static Large-bucket play-cluster sizing for [NowPlayingSpicedWide] — a design
 * spitball OUTSIDE the Rite of the Raised Throne's named scope (campaign
 * `memory/proposed/campaign_rite_of_the_raised_throne.md` §5 names only
 * `NowPlayingProjection`, not this sibling mockup). Left as a hand-mirrored
 * constant, unchanged by this rite, rather than silently rewired to a budget
 * solved against a DIFFERENT canvas than what this composable actually renders
 * — its golden does not change from this rite.
 */
private val SpicedWidePlayCluster = ResolvedBudget(
    artworkFraction = 0.94f,
    playButtonSize = 120.dp,
    innerRingSize = 86.dp,
    cogOrnamentSize = 104.dp,
    progressRingSize = 86.dp,
    playIconSize = 40.dp,
    scrubberHeight = 40.dp,
    skipButtonSize = 48.dp,
    skipIconSize = SkipIconSize,
    deficitWarning = false,
    artGap = 8.dp,
    spacerXs = 10.dp,
    tabletLandscape = false, // hand-mirrored constant, unsolved — see KDoc above
)

@Composable
private fun NowPlayingSpicedWide() {
    val current = fakeSongs[3]
    val queue = fakeSongs.drop(4).take(5)
    DiagnosticFrame(TAB_L_W, 800) {
        Row(Modifier.fillMaxSize()) {
            // ── LEFT — big artwork anchor ──
            Box(
                modifier = Modifier.weight(0.54f).fillMaxHeight().padding(30.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.94f)
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF242424))
                        .border(1.dp, Color(0xFF333333), RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("♪", color = Color(0xFF3C3C3C), fontSize = 120.sp)
                }
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(MockDivider))
            // ── RIGHT — controls + queue ──
            Column(
                modifier = Modifier.weight(0.46f).fillMaxHeight().padding(horizontal = 28.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("+ VOX MACHINA +", color = WarmWhiteAccent, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(3.dp))
                Box(Modifier.fillMaxWidth(0.3f).height(1.dp).background(Color(0xFF555555)))
                Spacer(Modifier.height(20.dp))

                Text(current.title,
                    style = MaterialTheme.typography.headlineSmall.copy(fontFamily = OutfitFontFamily, fontWeight = FontWeight.Normal, letterSpacing = 0.035.em),
                    color = WarmWhiteAccent, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Text(current.artist,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                    color = SoftWhite.copy(alpha = 0.85f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
                val khz = (current.sampleRate ?: 44100) / 1000
                Text("FLAC · ${current.bitDepth ?: 16}-bit · $khz kHz",
                    style = MaterialTheme.typography.labelSmall, color = SoftWhite.copy(alpha = 0.5f))
                Spacer(Modifier.height(6.dp))
                Text("BIT PERFECT",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, color = BadgeBitPerfect)

                Spacer(Modifier.height(20.dp))
                // Scrubber
                Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(SoftWhite.copy(alpha = 0.18f))) {
                    Box(Modifier.fillMaxWidth(0.42f).fillMaxHeight().background(WarmWhiteAccent))
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("1:37", color = SoftWhite.copy(alpha = 0.5f), fontSize = 11.sp)
                    Text("−2:31", color = SoftWhite.copy(alpha = 0.5f), fontSize = 11.sp)
                }

                Spacer(Modifier.height(14.dp))
                // Transport
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(ImageVector.vectorResource(R.drawable.ic_transport_shuffle), "Shuffle", tint = SoftWhite.copy(alpha = 0.35f),
                            modifier = Modifier.size(SkipIconSize))
                    }
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(ImageVector.vectorResource(R.drawable.ic_transport_skip_previous), "Previous", tint = WarmWhiteAccent,
                            modifier = Modifier.size(SkipIconSize))
                    }
                    CogPlayButton(SpicedWidePlayCluster)
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(ImageVector.vectorResource(R.drawable.ic_transport_skip_next), "Next", tint = WarmWhiteAccent,
                            modifier = Modifier.size(SkipIconSize))
                    }
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(ImageVector.vectorResource(R.drawable.ic_transport_repeat), "Repeat", tint = SoftWhite.copy(alpha = 0.35f),
                            modifier = Modifier.size(SkipIconSize))
                    }
                }

                Spacer(Modifier.height(22.dp))
                // Always-visible queue rail
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("UP NEXT", style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.5.sp),
                        color = SoftWhite.copy(alpha = 0.5f))
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f).height(1.dp).background(Color(0xFF2A2A2A)))
                }
                Spacer(Modifier.height(6.dp))
                queue.forEach { QueueRow(it) }
            }
        }
    }
}

@Composable
private fun QueueRow(song: Song) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(38.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFF222222)),
            contentAlignment = Alignment.Center,
        ) { Text("♪", color = Color(0xFF3A3A3A), fontSize = 15.sp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(song.title, style = MaterialTheme.typography.labelLarge, color = Color.White,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(song.artist, style = MaterialTheme.typography.labelSmall, color = SoftWhite.copy(alpha = 0.55f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text(fmtDur(song.durationMs), style = MaterialTheme.typography.labelSmall, color = SoftWhite.copy(alpha = 0.5f))
    }
}

@PreviewTest
@Preview(name = "Proposed — NowPlaying Spiced Full-Width — Landscape 1280×800", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ProposedNowPlayingSpicedWideLandscape() {
    NowPlayingSpicedWide()
}
