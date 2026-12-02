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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.exemplarAlbumArtUri
import com.voxmachinaaudio.player.data.normalizedDiscNumber
import com.voxmachinaaudio.player.data.matchesArtist
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.formatTrackDuration


/**
 * Discriminates the two operating modes of the Cantor Obscura surface.
 *
 * - [ALBUM]: the panel lists the tracks of the currently-playing album.
 * - [ARTIST]: the panel lists the albums attributed to the currently-playing artist.
 *
 * Placement: top of `CantorObscuraPanel.kt` rather than a separate file, because the
 * enum is tightly coupled to the panel composable — it drives the panel's list content,
 * header text, and library-affordance navigation target. Co-locating avoids a one-line
 * file and keeps the full panel API surface in one place for future editors.
 */
enum class CantorMode { ALBUM, ARTIST }


/**
 * Returns the sorted track list for the album that [song] belongs to, drawn from
 * [allSongs].
 *
 * Returns `null` when [song.albumId] is 0L (Samsung OEM MediaStore corrupt rows where
 * Android returns 0L on null ALBUM_ID columns). All
 * `SOURCE_FILESYSTEM` songs carry a stable synthetic negative album ID assigned via
 * `FilesystemScanPolicy.syntheticAlbumId(album, albumArtist ?: artist)` — the album-level
 * artist is preferred when witnessed, falling back to per-track artist when absent. This
 * keying is what makes compilations and CUE-enriched DSD (per-track PERFORMER variation
 * over a shared album-level PERFORMER) collapse onto a single album identity here. See
 * [MediaAnnalist.kt:1014] for the live cascade. The 0L path is Samsung-OEM-only.
 *
 * **Sort:** filtered list is ordered by [normalizedDiscNumber] ascending then
 * `trackNumber ?: Int.MAX_VALUE` ascending — routed through the SAME shared disc-fold as
 * `MusicRepository.tracksByAlbum` and `groupTracksByDisc`, so a `DISCNUMBER=0` track sorts
 * into the disc-1 run identically across every album surface.
 *
 * **Defensive null:** returns `null` if the filtered list is empty (data inconsistency;
 * the current track should always match its own `albumId`).
 *
 * @param song The currently-playing track whose album is to be looked up.
 * @param allSongs The full in-memory song snapshot from the ViewModel.
 * @return Sorted `List<Song>` for the album, or `null` when no album metadata is present.
 */
internal fun albumLookup(song: Song, allSongs: List<Song>): List<Song>? {
    if (song.albumId == 0L) return null
    val tracks = allSongs
        .filter { it.albumId == song.albumId }
        .sortedWith(compareBy({ normalizedDiscNumber(it.discNumber) }, { it.trackNumber ?: Int.MAX_VALUE }))
    return if (tracks.isEmpty()) null else tracks
}


/**
 * Returns the album list for the artist that [song] belongs to, drawn from [allSongs].
 *
 * **Invariant 5 — artist-string equality contract:**
 * 1. Leading/trailing whitespace is stripped via Kotlin's `String.trim()` (Unicode whitespace,
 *    NOT locale-dependent) on both song strings before comparison.
 * 2. Case-insensitive equality is applied post-trim via [matchesArtist] — the single
 *    canonical predicate shared across all five Invariant-5 boundary sites.
 *
 * All `SOURCE_FILESYSTEM` songs (DSD / APE / WavPack /
 * AIFF / Opus) carry a stable synthetic **negative** album ID assigned via
 * `FilesystemScanPolicy.syntheticAlbumId(album, albumArtist ?: artist)` — the album-level
 * artist is preferred when witnessed, falling back to per-track artist when absent (see
 * [MediaAnnalist.kt:1014] for the live cascade). Negative IDs satisfy `albumId != 0L`, so
 * niche-format songs participate in artist-mode discography lists on equal footing with
 * MediaStore songs. Invariant 7 (`albumId != 0L` exclusion) is retained — Samsung OEM
 * MediaStore corrupt rows (`albumId == 0L`, e.g. Tab S6/S8/S9 family with absent ALBUM_ID
 * metadata) are excluded by the `it.albumId != 0L` predicate in the filter above.
 *
 * Note: a Various-Artists compilation collapses to one `albumId` under the album-artist
 * keying. Distinct-by-`albumId` here returns one `AlbumSummary` for the comp, and the
 * `albumSongs` filter below counts ALL tracks in the comp (not just those by `song.artist`).
 * `trackCount` therefore reflects the full album, not the per-artist contribution. This is
 * a known consequence of album-identity-by-album-artist; future per-artist-filtered counts
 * are out of scope here.
 *
 * **Sort:** descending [AlbumSummary.year] (unknown/null sorts last), then ascending
 * [AlbumSummary.albumName]. Mirrors the discography-chronology convention: most recent
 * album first, ties resolved alphabetically.
 *
 * @param song The currently-playing track whose artist's discography is to be looked up.
 * @param allSongs The full in-memory song snapshot from the ViewModel.
 * @return `List<AlbumSummary>` for the artist's distinct albums; empty if no matches.
 */
internal fun artistLookup(song: Song, allSongs: List<Song>): List<AlbumSummary> {
    return allSongs
        .filter { matchesArtist(it.artist, song.artist) && it.albumId != 0L }
        .distinctBy { it.albumId }
        .map { representative ->
            // Collect all songs from this album to compute accurate trackCount and year.
            val albumSongs = allSongs.filter { it.albumId == representative.albumId }
            AlbumSummary(
                albumName = representative.album,
                albumId = representative.albumId,
                artistName = representative.artist.trim(),
                albumArtUri = exemplarAlbumArtUri(albumSongs),
                trackCount = albumSongs.size,
                totalDurationMs = albumSongs.sumOf { it.durationMs },
                year = representative.releaseYear,
            )
        }
        .sortedWith(
            compareByDescending<AlbumSummary> { it.year }
                .thenBy { it.albumName },
        )
}


/**
 * The revealed surface of the Cantor Obscura.
 *
 * Renders the album's track listing within the artwork-square bounds that the caller
 * declares via [modifier]. It is composed inside a [CantorDissolution]
 * sibling overlay on `NowPlayingScreen`.
 *
 * **Layout structure** per `registry.L2` (Catalog list-row zone):
 * - Header: album name at `registry.H4 Tier 0 floor` typography (plain `Text` at
 *   14.sp, `SemiBold`, 4.6.sp letterSpacing, `Shadow(blurRadius = 12f)`,
 *   `WarmWhiteAccent`, center-aligned, `maxLines = 1`, marquee overflow per
 *   `registry.L1`).
 *   The panel is inside the playing track's own artwork pane; applying the full Tier 0
 *   typography directly is the default pending ratification of
 *   the `registry.H1` hero-frame panel-level extension.
 * - Header row layout per `registry.H8` affordance-clearance pattern: library
 *   affordance `IconButton` (CenterStart) + centered marquee title (`weight(1f)`) +
 *   X dismiss `IconButton` (CenterEnd). Both 48dp tap targets via `IconButton`'s
 *   internal `minimumInteractiveComponentSize()`. Library icon is `LibraryBooks`
 *   (AutoMirrored, RTL-correct) tinted `SoftWhite.copy(alpha = 0.6f)` — subdued vs.
 *   the X (primary dismiss). When `onAlbumClick` is `null`, the library affordance
 *   is replaced with a 48dp `Spacer` to keep the title visually centered.
 * - `LazyColumn` below the lux underline for the track list (`registry.L2` scroll).
 *
 * **Track-row composable** (private, single-site `registry.T1` path-(a) carve-out):
 * - Track number: `labelSmall`, monospace, `DimWhite`-equivalent faint color, fixed width.
 * - Title: `bodyLarge`, `weight(1f)`, `basicMarquee`, `SoftWhite` / `WarmWhiteAccent`
 *   (currently-playing). Color cross-fades over ~150ms `EaseInOutCubic`.
 * - Duration: `labelSmall`, right-aligned, fixed-width cap at "0:00:00".
 *
 * **No lux underline** on currently-playing row — `registry.M1` reserves lux for header
 * contexts. The `WarmWhiteAccent` color shift is the sole currently-playing indicator.
 *
 * **`LazyListState.animateScrollToItem`** — when [currentlyPlayingTrackId] changes to a
 * row that is outside the visible window, the list scrolls to bring it into view.
 *
 * **Mode-swap mechanism (in-place crossfade):**
 * a single mode-toggle affordance sits between the lux underline and the [LazyColumn].
 * Tapping it (or tapping an [ObscuraAlbumRow] in artist-mode) commits
 * the new `cantorMode` and the associated `obscura*` content fields **directly** in
 * `NowPlayingScreen`'s `onModeSwap` / `onAlbumRowTap` callbacks. The Cantor itself does NOT
 * dissolve out — it stays at `progress = 1`. Inside this composable, the [LazyColumn] body
 * is wrapped in a `Crossfade(targetState = mode, animationSpec = tween(320, EaseInOutCubic))`
 * that handles the visual transition. Chrome (header text, lux underline, mode toggle) flips
 * instantly; only the list body crossfades.
 *
 * Entry points: (a) artist-name tap with sentinel suppression
 * (ARTIST_TAP_SENTINELS in NowPlayingScreen.kt); (b) polymorphic library
 * affordance — ALBUM mode navigates to AlbumDetail, ARTIST mode navigates to ArtistDetail
 * via `android.net.Uri.encode` (a path-segment-correct percent-only encoder;
 * `URLEncoder.encode` is a form-encoder that mismatches Nav-Compose's
 * path-segment `Uri.decode` on literal '+' chars in artist names such as "Love Live
 * Life+One". Names such as AC/DC, Sunn O))), Godspeed You! Black Emperor are handled
 * correctly);
 * (c) combined auto-dismiss discriminator
 * (currentPlayingAlbumAndArtist) keyed on both albumId and artist string per cantorMode.
 *
 * @param albumName Album name rendered in the header.
 * @param albumTracks Sorted track list for the album (pre-resolved by caller via
 *   [albumLookup]). The panel does not own caching; the `NowPlayingScreen` caller writes
 *   this directly on mode-swap (in-place crossfade). Invalidation is the caller's
 *   responsibility.
 * @param currentlyPlayingTrackId The `Song.id` of the track currently playing, or `null`
 *   when no metadata is available or when the currently-playing track is not in this album.
 *   The `albumId == 0L` case (which produces `null` here) arises only from Samsung OEM
 *   MediaStore corrupt rows where Android returns 0L on null ALBUM_ID columns — not from
 *   niche-format `SOURCE_FILESYSTEM` songs, which carry synthetic negative album IDs.
 * @param onTrackTap Invoked when the listener taps a track row. The upstream caller
 *   converts the [Song] to a `List<OneFilePlaybackRequest>` before calling
 *   `viewModel.startQueuePlayback(...)`.
 * @param onDismiss Invoked when the listener taps the X button. It triggers the
 *   reverse dissolution.
 * @param mode The operating mode of the panel. [CantorMode.ALBUM] (default) lists the
 *   album's tracks via [albumTracks]; [CantorMode.ARTIST] lists the artist's albums via
 *   [artistAlbums]. The default
 *   value `CantorMode.ALBUM` preserves source-compatibility for ALL existing callsites —
 *   callers that do not supply this parameter continue to compile and behave identically to
 *   the album-only panel.
 * @param artistAlbums The artist's album list for [CantorMode.ARTIST] rendering, produced by
 *   [artistLookup]. Defaults to `emptyList()` — preserves compile-compatibility for all ≥12
 *   existing callsites that do not yet pass artist-mode data; they continue to render in ALBUM
 *   mode.
 * @param artistName The artist name displayed as the panel header in [CantorMode.ARTIST] mode.
 *   Defaults to `null` — preserves compile-compatibility for all ≥12 existing callsites;
 *   when null and mode is ARTIST, the header renders an empty string (data not yet available).
 * @param currentlyPlayingAlbumId The `Song.albumId` of the track currently playing, used to
 *   highlight the active album row in [CantorMode.ARTIST] mode. Defaults to `null` (no
 *   highlight). Also serves as
 *   the list-identity token in the ALBUM-mode scroll-rekey `LaunchedEffect` — a change
 *   on an unchanged [currentlyPlayingTrackId] signals a mid-flight
 *   album re-split and triggers scroll re-derivation against the refreshed [albumTracks]. See the
 *   inline "List-identity key" note at the effect for the full rationale.
 * @param onAlbumClick Optional callback invoked when the listener taps the album-disc
 *   affordance at the row's start. Glyph: `Icons.Outlined.Album` — single thin-line
 *   disc, elegant at 18dp, forward-compat with polymorphic-Cantor (artist-mode swaps
 *   to `Icons.Outlined.Person`). The caller (NowPlayingScreen) navigates to
 *   `AlbumDetailScreen` with the current `albumId` and dismisses the obscura. When
 *   `null`, the icon is replaced with a 28dp Spacer to keep the title visually centered.
 * @param albumArtPainter Painter for the artwork snapshot used by the [CantorDissolution]
 *   modern rack-focus rite (API 31+). Threaded through from `NowPlayingScreen` via the
 *   [CantorDissolution] `albumArtPainter` parameter — this panel parameter exists solely
 *   for compile-compatibility at the 12 call sites that pass `CantorObscuraPanel` as the
 *   content lambda of [CantorDissolution]. The panel itself does **not** consume or render
 *   this painter; it is the caller's responsibility to pass it to [CantorDissolution]
 *   directly. Defaults to `null` so all existing call sites (androidTest, screenshotTest)
 *   compile without modification.
 * @param transparentBackground When `true`, the panel omits its own MatteBlack background
 *   fill so the [CantorDissolution] dissolution rite's scrim layer can serve as the panel
 *   chrome. When `false`, the panel renders an opaque MatteBlack background —
 *   required when the dissolution rite provides no scrim layer — i.e., the `false` default
 *   is appropriate only for test/preview callers that instantiate the panel outside any
 *   `CantorDissolution` wrapper. Defaults to `false`. The auramite border and 12.dp
 *   rounded clip apply unchanged in both modes.
 * @param onModeSwap Invoked when the listener taps the mode-toggle affordance. The callback
 *   receives the NEW target [CantorMode] (the opposite of the current [mode]). The caller
 *   (`NowPlayingScreen`) commits `cantorMode` and the new-mode `obscura*` fields directly
 *   (in-place crossfade — the Cantor itself does not dissolve out). Defaults to `null`
 *   — preserves source-compatibility for all existing call sites (test, preview, screenshot);
 *   the toggle renders but tapping is a no-op when the callback is absent.
 * @param onAlbumRowTap Invoked when the listener taps an [ObscuraAlbumRow] in
 *   [CantorMode.ARTIST] mode (tap navigates within the Cantor to album-mode
 *   for the tapped album). The callback receives the [AlbumSummary] of the tapped album. The
 *   caller writes `cantorMode = ALBUM` and the album fields directly; the body Crossfade
 *   handles the visual shift. Defaults to `null` — preserves source-compatibility for existing
 *   call sites; row tap is a no-op when absent.
 * @param modifier Applied to the outermost [Box]. The caller provides
 *   `Modifier.fillMaxWidth(fraction).aspectRatio(1f)` matching the artwork-card chain.
 */
@Composable
fun CantorObscuraPanel(
    albumName: String,
    albumTracks: List<Song>,
    currentlyPlayingTrackId: Long?,
    onTrackTap: (Song) -> Unit,
    onDismiss: () -> Unit,
    mode: CantorMode = CantorMode.ALBUM,
    artistAlbums: List<AlbumSummary> = emptyList(),
    artistName: String? = null,
    currentlyPlayingAlbumId: Long? = null,
    onAlbumClick: (() -> Unit)? = null,
    onModeSwap: ((CantorMode) -> Unit)? = null,
    onAlbumRowTap: ((AlbumSummary) -> Unit)? = null,
    albumArtPainter: Painter? = null,
    transparentBackground: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val lazyListState: LazyListState = rememberLazyListState()

    // [mode] structural branching: ALBUM → AlbumTrackRow list,
    // ARTIST → ObscuraAlbumRow list (see list branch ~line 610), and header text
    // (artistName in ARTIST mode, albumName in ALBUM mode — see Text ~line 487).
    // The artist-name tap entry point sets mode = ARTIST in production.

    // Hero-frame icon sizing — fixed 28/18 across Compact/Regular/Large per
    // registry.H1 hero-frame canon at NowPlayingScreen's "+ VOX MACHINA +".
    // The doctrinal home for upward scaling here is a NEW
    // bucket beyond Large — a future XLarge / Tablet / Foldable bucket added
    // to VoxScreenClass + VoxDimensions, which would amend Geometric Canon II.4
    // ("no-tablet" rule). Until that bucket exists, the Cantor stays in lock-step
    // with the canonical hero-frame sizing across the current Compact–Large range.

    // ── Currently-playing auto-scroll ────────────────────────────────────────
    // When the playing track changes (same-album advance), scroll the new row
    // into view if it is outside the visible window.
    //
    // Mode guard: only fire on the ALBUM list.
    // In ARTIST mode the [lazyListState] above is the ALBUM list's state — fading
    // out behind the Crossfade — and animating its scroll would be wasted work on
    // a list the user has already navigated away from. The Crossfade keeps both
    // phases composed during the 320 ms transition; the ALBUM branch's state
    // animation would still resolve, just on a layer the user cannot see.
    //
    // List-identity key:
    // [currentlyPlayingAlbumId] is added to the key set as the list-identity token. On a
    // mid-flight album re-split the caller RE-ANCHORS the ALBUM Cantor — [albumTracks]
    // becomes a DIFFERENT list while [currentlyPlayingTrackId] is UNCHANGED (same track
    // playing). Without the list-identity token the effect would not restart, holding a
    // scroll index computed against the prior 30-track list even though [albumTracks] is
    // now the 15-track split — an out-of-bounds read one frame later. Keying on the
    // album-id (which the caller writes SYNCHRONOUSLY with [albumTracks] in the same
    // non-suspending block — no two-hop remember/State chain, so the effect reads the
    // matching pair) makes the key-change the cancel/restart that re-derives the index
    // against the fresh list. In Compose key-change IS the atomic cancel/restart idiom.
    LaunchedEffect(currentlyPlayingTrackId, mode, currentlyPlayingAlbumId) {
        if (mode != CantorMode.ALBUM) return@LaunchedEffect
        if (currentlyPlayingTrackId == null) return@LaunchedEffect
        val newIndex = albumTracks.indexOfFirst { it.id == currentlyPlayingTrackId }
        if (newIndex < 0) return@LaunchedEffect
        val visibleItems = lazyListState.layoutInfo.visibleItemsInfo
        val isVisible = visibleItems.any { it.index == newIndex }
        if (!isVisible) {
            lazyListState.animateScrollToItem(newIndex)
        }
    }

    // Panel surface treatment:
    //   - ARTWORK_PANEL_CORNER_RADIUS_DP rounded corners matching TrackArtworkCard at NowPlayingScreen.kt:4540
    //   - opaque MatteBlack background per registry.C1 (background/surface category)
    //     — UNLESS transparentBackground=true, in which case the panel renders
    //     without its own MatteBlack fill so the rack-focus rite's middle scrim layer
    //     can serve as the panel chrome. On the
    //     legacy curtain path (API 29-30) and on test/preview callers, the default
    //     false keeps the opaque-MatteBlack behavior.
    //   - auramite sweep-gradient border per registry.D-by-analogy (same auramite
    //     borders as the dialog box; follows the outline of the album art).
    // The legacy path (API 29–30) provides listing
    // readability via the `legacyCurtainScrimAlpha` scrim inside CantorDissolutionLegacyCurtain.
    // The panel's own MatteBlack background fill is not used on either API tier;
    // `transparentBackground = true` is unconditional at all call sites.
    // Tap-swallower: the panel's Box/Column/Row/Text composables are not
    // pointer-event consumers by default. Without this, taps that miss every clickable
    // child (e.g., on the header text band, on dead space between header and lux underline,
    // on the gap below the list) propagate down to the underlying TrackArtworkCard's
    // combinedClickable in NowPlayingScreen, which re-opens the Cantor in ALBUM mode
    // — producing the "tapping the header takes you to album view" symptom.
    // `indication = null` + an empty `MutableInteractionSource` means no ripple / no
    // focus surface; we are using `clickable` solely to consume otherwise-unhandled taps.
    val tapSwallowerInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))
            .let { if (transparentBackground) it else it.background(MatteBlack) }
            .auramiteBorderArtwork()
            .clickable(
                interactionSource = tapSwallowerInteraction,
                indication = null,
                onClick = {},
            ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ── Header row — library affordance + title + X dismiss ────────
            // Three-element Row per registry.H8 affordance-clearance pattern:
            // [LibraryBooks IconButton at start, 48dp]  +  [centered marquee title weight(1f)]
            //                                          +  [Close IconButton at end, 48dp].
            // The library icon, when onAlbumClick is non-null, navigates to AlbumDetail
            // (NowPlayingScreen owns the navigation; the panel calls back). Forward-compat
            // with the polymorphic-Cantor expansion: artist-mode will swap the destination
            // to the artist page without changing the panel API. Tinted SoftWhite at 60%
            // alpha — subdued vs. the X (which is the primary dismiss affordance).
            //
            // Top padding voxDims.spacerMd; bottom 0 so registry.H5 Spacer(2.dp) below
            // dominates the gap to the lux underline (registry.H5 sub-bucket sentinel
            // takes precedence over generic bucket
            // discipline).
            // 28.dp IconButton + 18.dp glyph + 0.6 alpha pattern matches
            // NowPlayingScreen's inline "+ VOX MACHINA +" header at line 1784+ —
            // registry.B2 narrow exception per registry.H1 hero-framing clause.
            // Tight row height (~28dp) keeps the title close to the panel's top
            // edge instead of pushing the icons to ~48dp from top with default
            // IconButton sizing. Touch-target degradation accepted: 28dp visual
            // bounds < 48dp canonical minimum (geometric.II.5). Documented carve-out
            // per registry.H1 hero-framing fallback — symmetric with the panel's
            // other inline header affordances.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Visual coherence — corner icons equidistant from top and side.
                // The glyph's distance to each
                // panel edge is determined entirely by the IconButton's internal 5dp
                // centering padding (28dp container - 18dp glyph = 10dp / 2 = 5dp on
                // each side of the glyph). With Row top=0 and start=0, both glyphs
                // sit ~5dp from the panel's top and side edges — perfectly equidistant
                // tucked into the rounded-corner region.
                // Library affordance (CenterStart). Hidden via Spacer when null so the
                // title remains visually centered between symmetric 28dp slots.
                if (onAlbumClick != null) {
                    IconButton(
                        onClick = onAlbumClick,
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Album,
                            contentDescription = "Open album page",
                            tint = SoftWhite.copy(alpha = 0.6f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(28.dp))
                }
                // Title — center, weight(1f) + marquee per registry.L1.
                // Tier 0 typography at 14.sp floor (registry.H3 + H4 Tier 0; H1 panel-
                // extension hero-frame fallback).
                // In ARTIST mode the header shows the artist name (from [artistName]);
                // ALBUM mode shows the album name as before.
                Text(
                    text = if (mode == CantorMode.ARTIST) artistName ?: albumName else albumName,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 4.6.sp,
                        // 14.sp Tier 0 floor — registry.H4 lockAtFloor pattern. Upward
                        // scaling to genuinely larger surfaces (tablets/foldables)
                        // is reserved for a future XLarge bucket beyond the current
                        // Compact–Large range, NOT for in-range bucket variation.
                        fontSize = 14.sp,
                        shadow = Shadow(
                            color = MatteBlack,
                            offset = Offset.Zero,
                            blurRadius = 12f,
                        ),
                    ),
                    color = WarmWhiteAccent,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .basicMarquee(iterations = Int.MAX_VALUE),
                )
                // X dismiss (CenterEnd). Same 28dp/18dp sizing as the library
                // affordance for visual symmetry; SoftWhite at full opacity (vs. the
                // library's 0.6f alpha) signals primary-vs-secondary affordance hierarchy.
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Close track listing",
                        tint = SoftWhite,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // ── Lux underline — registry.H5 ───────────────────────────────
            // Separator between header and track list. Same shape as the dialog title's
            // lux underline (VoxDialogTitle.kt:62–75) and registry.H5: 0.3 width × 1dp
            // horizontal gradient through WarmWhiteAccent at 0.5 alpha. Spacer above
            // = 2.dp per registry.H5 sub-bucket sentinel; spacer below = 8.dp matching
            // the prior bottom-padding of the header for visual rhythm continuity.
            Spacer(modifier = Modifier.height(2.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.3f)
                    .height(1.dp)
                    .align(Alignment.CenterHorizontally)
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                WarmWhiteAccent.copy(alpha = 0f),
                                WarmWhiteAccent.copy(alpha = 0.5f),
                                WarmWhiteAccent.copy(alpha = 0f),
                            ),
                        ),
                    ),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerXs))

            // ── Mode toggle — between lux underline and LazyColumn ────────
            // Hybrid by VoxScreenClass.
            // Both implementations bind to the same cantorMode state (read) and the
            // same onModeSwap dispatch (write). When onModeSwap is null (existing call
            // sites not yet updated — tests, previews), the toggle is absent from composition.
            // Compact + Compact-Short: zero vertical padding — the 48dp IconButton's
            // intrinsic interactive size is the entire vertical budget
            // (Compact-Short LazyColumn cannot absorb extra padding).
            // Regular + Large: two FilterChips with weight(1f) per chip, matching the
            // ViewModeSelector precedent at LibraryScreen.kt:2261.
            if (onModeSwap != null) {
                CantorModeToggle(
                    mode = mode,
                    onSwap = onModeSwap,
                    voxDims = voxDims,
                )
            }

            // ── Track / Album list — registry.L2 ─────────────────────────
            // LazyColumn with native catalog scroll behavior + Codex-Machina-ToC-style
            // scrollbar: SoftWhite track at 0.15 alpha
            // and thumb at 0.50 alpha, 4.dp wide, drawn only when overflow exists.
            // Scrollbar implementation lives in shared ui/components/VoxScrollbar.kt
            // (shared by all list surfaces). Avoids
            // inter-row dividers (which would push toward iTunes-list-chrome and
            // away from Vox restraint discipline) while preserving overflow legibility.
            //
            // ARTIST mode: renders [ObscuraAlbumRow] × N from [artistAlbums].
            // Row onClick wires to onAlbumRowTap (album-row-tap mode swap). When
            // onAlbumRowTap is null (existing call sites — tests, previews), tap is no-op.
            // ALBUM mode: renders [AlbumTrackRow] × N from [albumTracks] (unchanged).
            //
            // In-place mode-swap crossfade: the two LazyColumn branches crossfade
            // against each other when [mode] toggles (a dissolve-out-and-in sequencing in
            // NowPlayingScreen would fade the cantor to bare album art mid-swap). Each
            // crossfade phase composes its own LazyListState (via
            // `rememberLazyListState()` inside the Crossfade content lambda) — that is by
            // design: artist-mode and album-mode lists have unrelated scroll positions.
            // The outer top-level [lazyListState] (line 346) and its currently-playing
            // auto-scroll [LaunchedEffect] (line 383) drive the ALBUM branch's state.
            Crossfade(
                // Duration tuned for deliberate feel: 180 ms reads as snappy/abrupt; 320 ms registers as an
                // intentional shift while staying well inside Nielsen's "intentional vs sluggish" 500 ms threshold.
                // EaseInOutCubic matches the Cantor entry/exit dissolution's easing, keeping
                // the in-place mode-swap aesthetically of-a-piece with the dissolution.
                targetState = mode,
                animationSpec = tween(320, easing = EaseInOutCubic),
                label = "cantorModeCrossfade",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { activeMode ->
                if (activeMode == CantorMode.ARTIST) {
                    val artistListState = rememberLazyListState()
                    LazyColumn(
                        state = artistListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .lazyVerticalScrollbar(artistListState),
                    ) {
                        itemsIndexed(artistAlbums, key = { _, album -> album.albumId }) { _, album ->
                            ObscuraAlbumRow(
                                album = album,
                                isCurrentlyPlaying = album.albumId == currentlyPlayingAlbumId,
                                onClick = { onAlbumRowTap?.invoke(album) },
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        state = lazyListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .lazyVerticalScrollbar(lazyListState),
                    ) {
                        itemsIndexed(albumTracks, key = { _, song -> song.id }) { _, song ->
                            AlbumTrackRow(
                                track = song,
                                isCurrentlyPlaying = song.id == currentlyPlayingTrackId,
                                onTrackTap = onTrackTap,
                                contrastShadow = true,
                            )
                        }
                    }
                }
            }
        }

    }
}


/**
 * Hybrid mode-toggle affordance for the Cantor Obscura panel.
 *
 * Branches on [voxDims.screenClass]:
 * - **Compact + Compact-Short** (`VoxScreenClass.Compact`): single `IconButton` swap-toggle.
 *   Glyph is `LibraryBooks` when [mode] == ARTIST (button means "switch to album") and
 *   `Person` when [mode] == ALBUM (button means "switch to artist"). The outer [Row] carries
 *   **zero** `padding(vertical = ...)` — the `IconButton`'s intrinsic 48 dp interactive size
 *   is the entire vertical budget (budget protection for Compact-Short).
 * - **Regular + Large** (`VoxScreenClass.Regular`, `VoxScreenClass.Large`): two `FilterChip`s
 *   ("Artist" / "Album") with `weight(1f)` per chip, mirroring `ViewModeSelector` at
 *   `LibraryScreen.kt:2261`. Tab tap inverts the mode.
 *
 * Both implementations invoke [onSwap] with the target [CantorMode] (the opposite of [mode]).
 * The caller (`CantorObscuraPanel`) wires [onSwap] to the `onModeSwap` callback, which in
 * `NowPlayingScreen` commits the new `cantorMode` and content fields directly (in-place
 * crossfade). The `CantorObscuraPanel` body's `Crossfade` paints the visual transition.
 *
 * @param mode The current [CantorMode] — used to derive glyph state and chip selection.
 * @param onSwap Invoked with the new target [CantorMode] when the listener taps the toggle.
 * @param voxDims Current [VoxDimensions] from [LocalVoxDimensions.current].
 */
@Composable
private fun CantorModeToggle(
    mode: CantorMode,
    onSwap: (CantorMode) -> Unit,
    voxDims: com.voxmachinaaudio.player.ui.util.VoxDimensions,
) {
    val newMode = if (mode == CantorMode.ALBUM) CantorMode.ARTIST else CantorMode.ALBUM

    when (voxDims.screenClass) {
        VoxScreenClass.Compact -> {
            // Compact + Compact-Short: swap-toggle — single IconButton.
            // Row has NO vertical padding — IconButton's 48dp intrinsic interactive size
            // is the entire vertical budget (Compact-Short protection).
            // Glyph: LibraryBooks when in ARTIST mode (tap = "switch to album-view");
            //        Person when in ALBUM mode (tap = "switch to artist-view").
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onSwap(newMode) },
                ) {
                    Icon(
                        imageVector = if (mode == CantorMode.ARTIST)
                            Icons.AutoMirrored.Outlined.LibraryBooks
                        else
                            Icons.Filled.Person,
                        contentDescription = if (mode == CantorMode.ARTIST)
                            "Switch to album view"
                        else
                            "Switch to artist view",
                        tint = SoftWhite.copy(alpha = 0.7f),
                    )
                }
            }
        }

        // XLarge/XXLarge fall through to the
        // Regular/Large tab-strip branch — this panel is an embedded surface inside the Album/Artist
        // detail pager, with no tablet-pane treatment of its own.
        VoxScreenClass.Regular,
        VoxScreenClass.Large,
        VoxScreenClass.XLarge,
        VoxScreenClass.XXLarge -> {
            // Regular + Large: tab strip — two FilterChips with weight(1f) per chip.
            // Mirrors ViewModeSelector at LibraryScreen.kt:2261. Horizontal padding
            // matches header inset for visual alignment; no vertical padding so the
            // chip-to-lux gap collapses to the single spacerXs Spacer above (canonical
            // precedent: ViewModeSelector at LibraryScreen.kt:2261).
            //
            // Touch-halo suppression: Material3 inflates each FilterChip's touch zone to
            // 48dp via internal minimumInteractiveComponentSize(), adding ~8dp invisible
            // padding above and below the 32dp visible chip. With the tight spacerXs gap,
            // the Album chip's 8dp upward halo sits within ~10dp of
            // the header's bottom edge. In ARTIST mode a finger tap on the panel title
            // text bleeds downward into the Album chip's halo, firing onSwap(ALBUM) —
            // i.e. tapping the header would take the user to ALBUM-mode obscura. Wrapping the Row in LocalMinimumInteractiveComponentSize
            // provides Dp.Unspecified collapses the invisible halo: touch zones match the
            // chips' 32dp visual size exactly. Touch-target trade-off: 32dp < 48dp canonical
            // floor (geometric.II.5). Accepted as hero-frame inline carve-out, consistent
            // with the panel's 28dp header IconButtons (registry.H1 panel-extension fallback).
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = voxDims.spacerMd),
                    horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
                ) {
                    FilterChip(
                        modifier = Modifier.weight(1f),
                        selected = mode == CantorMode.ARTIST,
                        onClick = { if (mode != CantorMode.ARTIST) onSwap(CantorMode.ARTIST) },
                        label = {
                            Text(
                                text = "Artist",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                            selectedLabelColor = WarmWhiteAccent,
                            containerColor = SoftWhite.copy(alpha = 0.04f),
                            labelColor = SoftWhite.copy(alpha = 0.55f),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = mode == CantorMode.ARTIST,
                            borderColor = SoftWhite.copy(alpha = 0.15f),
                            selectedBorderColor = WarmWhiteAccent.copy(alpha = 0.35f),
                        ),
                    )
                    FilterChip(
                        modifier = Modifier.weight(1f),
                        selected = mode == CantorMode.ALBUM,
                        onClick = { if (mode != CantorMode.ALBUM) onSwap(CantorMode.ALBUM) },
                        label = {
                            Text(
                                text = "Album",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                            selectedLabelColor = WarmWhiteAccent,
                            containerColor = SoftWhite.copy(alpha = 0.04f),
                            labelColor = SoftWhite.copy(alpha = 0.55f),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = mode == CantorMode.ALBUM,
                            borderColor = SoftWhite.copy(alpha = 0.15f),
                            selectedBorderColor = WarmWhiteAccent.copy(alpha = 0.35f),
                        ),
                    )
                }
            }
        }
    }
}

// 24dp thumbnail width — a sub-bucket sentinel below all voxDims.spacer* tokens
// (smallest is spacerXs = 6dp). Justified because album-art thumbnails in the
// artist-mode album list are perceptual anchors: they scale with the panel canvas
// (which itself scales with VoxScreenClass), but a thumbnail much larger than 24dp
// would crowd Compact-Short and dwarf the album name column on Compact. The fixed
// sentinel keeps thumbnails proportionally correct across all screen classes without
// per-bucket hand-tuning. Declared alongside the analogous AlbumTrackRow sentinels
// (widthIn(min = 20.dp) for the track-number column; widthIn(min = 32.dp) for the
// duration column).
private const val OBSCURA_ALBUM_ROW_THUMBNAIL_DP = 24


/**
 * Bespoke album-row composable for the Cantor Obscura panel in [CantorMode.ARTIST] mode.
 *
 * Parallels [AlbumTrackRow] but presents an album (cover thumbnail / name+year / track
 * count) rather than a track (number / title / duration). Structural layout matches the
 * track-row precedent — same outer `Row` modifier shape, same faint-color token, same
 * marquee overflow, same `minimumInteractiveComponentSize()` touch-target floor.
 *
 * **Currently-playing highlight:** when this album contains the currently-playing track
 * (i.e., [isCurrentlyPlaying] is `true`), the album name color cross-fades to
 * `WarmWhiteAccent` via `animateColorAsState` — matching [AlbumTrackRow]'s title
 * highlight pattern exactly (same animation spec: 150ms `EaseInOutCubic`).
 *
 * **Touch-target floor:** `Modifier.minimumInteractiveComponentSize()` on the outer
 * [Row] inflates the touch area to ≥ 48dp without altering visual layout (Geometric
 * Canon II.5). The natural row height (`padding(vertical = spacerXs)` + `bodyMedium`
 * ≈ ~36dp) is below the 48dp floor; the modifier closes the gap silently.
 *
 * **Thumbnail fallback:** when [AlbumSummary.albumArtUri] is `null` or fails to load,
 * renders a 24dp [VinylGroovePlaceholder] at reduced intensity to keep the layout column
 * stable regardless of art availability.
 *
 * @param album The album to render.
 * @param isCurrentlyPlaying `true` when this album contains the currently-playing track.
 *   Drives the `WarmWhiteAccent` highlight via `animateColorAsState`.
 * @param onClick Invoked when the listener taps the row; the caller wires it to the
 *   album-row-tap mode swap to ALBUM.
 */
@Composable
private fun ObscuraAlbumRow(
    album: AlbumSummary,
    isCurrentlyPlaying: Boolean,
    onClick: () -> Unit,
) {
    // Album name color cross-fade: SoftWhite ↔ WarmWhiteAccent over ~150ms ease-in-out.
    // Same spec as AlbumTrackRow title animation.
    val nameColor by animateColorAsState(
        targetValue = if (isCurrentlyPlaying) WarmWhiteAccent else SoftWhite,
        animationSpec = tween(durationMillis = 150, easing = EaseInOutCubic),
        label = "obscuraAlbumRowNameColor",
    )

    val voxDims = LocalVoxDimensions.current

    // Faint secondary text: SoftWhite at 50% alpha.
    // Matches AlbumTrackRow's faintColor — same token derivation, same reasoning.
    val faintColor = SoftWhite.copy(alpha = 0.5f)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .minimumInteractiveComponentSize()
            .padding(horizontal = voxDims.spacerMd, vertical = voxDims.spacerXs),
    ) {
        // Left zone: album art thumbnail at OBSCURA_ALBUM_ROW_THUMBNAIL_DP (24dp sentinel).
        // Rounded corners (4dp) give the thumbnail a softer frame than the panel's own 12dp
        // rounded clip — avoids a square thumbnail jarring against the panel's rounded chrome.
        // VinylGroovePlaceholder at 40% intensity when art is absent or load-fails.
        Box(
            modifier = Modifier
                .size(OBSCURA_ALBUM_ROW_THUMBNAIL_DP.dp)
                .clip(RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val artUri = album.albumArtUri
            if (artUri != null) {
                var loadFailed by remember(artUri) { mutableStateOf(false) }
                if (!loadFailed) {
                    AsyncImage(
                        model = artUri,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        onError = { loadFailed = true },
                    )
                } else {
                    VinylGroovePlaceholder(
                        modifier = Modifier.fillMaxSize(),
                        cornerRadius = 0f,
                        intensity = 0.40f,
                    )
                }
            } else {
                VinylGroovePlaceholder(
                    modifier = Modifier.fillMaxSize(),
                    cornerRadius = 0f,
                    intensity = 0.40f,
                )
            }
        }

        // Middle zone: album name + optional year, weight(1f) + marquee.
        // Year is rendered faintly on a separate line when present.
        // Inter-column padding matches AlbumTrackRow's spacerSm horizontal gap.
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = voxDims.spacerSm),
        ) {
            Text(
                text = album.albumName,
                style = MaterialTheme.typography.bodyMedium.copy(
                    shadow = Shadow(
                        color = MatteBlack,
                        offset = Offset.Zero,
                        blurRadius = 12f,
                    ),
                ),
                color = nameColor,
                maxLines = 1,
                modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
            )
            if (album.year != null) {
                Text(
                    text = album.year.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        shadow = Shadow(
                            color = MatteBlack,
                            offset = Offset.Zero,
                            blurRadius = 12f,
                        ),
                    ),
                    color = faintColor,
                    maxLines = 1,
                )
            }
        }

        // Right zone: track count, fixed minimum width, faint.
        // widthIn(min = 32.dp) is the sub-bucket sentinel matching the track-row's duration column.
        Text(
            text = album.trackCount.toString(),
            style = MaterialTheme.typography.labelSmall.copy(
                shadow = Shadow(
                    color = MatteBlack,
                    offset = Offset.Zero,
                    blurRadius = 12f,
                ),
            ),
            color = faintColor,
            maxLines = 1,
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = 32.dp),
        )
    }
}


