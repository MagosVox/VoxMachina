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

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.data.AlbumFidelityClassifier
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.normalizedDiscNumber
import com.voxmachinaaudio.player.ui.components.AlbumTrackRow
import com.voxmachinaaudio.player.ui.components.TrackContextMenu
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.components.HeaderAccent
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorderArtwork
import com.voxmachinaaudio.player.ui.util.formatAlbumDuration
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.voxmachinaaudio.player.ui.components.ARTWORK_PANEL_CORNER_RADIUS_DP
import com.voxmachinaaudio.player.ui.components.blurredAlphaLayer

/**
 * Album detail screen — tracks in disc/track order with hero art.
 *
 * Track rows use the shared AlbumTrackRow (registry.T1a) — the album-internal index row form.
 * Registry conformance: T1a (AlbumTrackRow adoption), T2b (debounced marquee via
 * AlbumTrackRow.marqueeActive), S1 (bucket-aware hero fraction),
 * S2 (spacer tokens), H4 (lockAtFloor), H5/M1 (no mid-block divider), H9 (spacerLg
 * below header), Geometric Canon II.3 (artistNameDeltaSp), O1 (auramiteBorderArtwork),
 * A1 (MatteBlack falloff), A5 (radial vignette).
 */
/**
 * Retain-last-non-blank reducer for the hero-art URI across a mid-flight album re-anchor.
 * Returns [incoming] when it is non-blank,
 * otherwise retains [previous]. This bridges only the transient null/blank window a re-split can
 * open (Coil re-keys its memory cache on the model value, so a blank one frame would flash the
 * hero to its placeholder). A genuinely different, non-blank successor cover still swaps — the
 * guard never pins a stale-but-valid URI over a fresh valid one.
 *
 * Extracted from the inline `LaunchedEffect(album.albumArtUri)` reducer so the behavior is
 * unit-provable (`AlbumDetailHeroArtTest`) against the same code the composable runs.
 */
internal fun stableHeroArtUri(previous: String?, incoming: String?): String? =
    if (!incoming.isNullOrBlank()) incoming else previous

/**
 * One disc's worth of tracks in the album-detail list.
 *
 * @param discNumber The 1-based disc number this group renders under. A `null`,
 *   zero, or negative [Song.discNumber] is normalized to disc `1` (see
 *   [groupTracksByDisc]). `DISCNUMBER=0` is a real "unknown" tagger convention
 *   (admitted by `VorbisCommentDecoder`), so it folds into disc 1 rather than
 *   fabricating a phantom "DISC 0" header.
 * @param tracks The disc's tracks, preserving the caller's incoming order. That order is
 *   the canonical [normalizedDiscNumber] → `trackNumber ?: Int.MAX_VALUE` → title sort
 *   applied upstream by `MusicRepository.tracksByAlbum` (data/MusicRepository.kt).
 */
internal data class DiscGroup(val discNumber: Int, val tracks: List<Song>)

/**
 * Group a [tracks] list into per-disc [DiscGroup]s for the album-detail subheader
 * rendering.
 *
 * ## Contract
 * - Grouping is **order-independent**: tracks are bucketed by distinct
 *   [normalizedDiscNumber], and the result is exactly ONE [DiscGroup] per
 *   distinct disc, sorted ascending by disc number — regardless of the incoming order. A
 *   given disc number therefore appears in exactly one group FOR ANY SINGLE CALL, so a
 *   duplicate disc-header key is structurally impossible **within one section's disc
 *   groups**. This function is called once per
 *   [RenderSection] — see `AlbumSectionRender.kt` — so cross-SECTION key disjointness is a
 *   separate guarantee, held by [RenderSection.discHeaderKey]'s `sectionIndex` namespacing,
 *   not by this function. On the Flat path (single implicit section) the two guarantees
 *   coincide and the legacy `"disc_header_$n"` key is exactly as collision-free.
 * - `null`, **zero**, or **negative** [Song.discNumber] is treated as **disc 1**
 *   (via the shared [normalizedDiscNumber] fold), matching the upstream sort key. In particular
 *   `DISCNUMBER=0` is a real "unknown" tagger convention (admitted by
 *   `VorbisCommentDecoder`); folding it into disc 1 prevents a phantom "DISC 0" header on
 *   what is physically a single disc. All such tracks land in the disc-1 group.
 * - Within each group, track order reflects the input's encounter order (`groupBy` is
 *   order-preserving within a bucket). Callers supply
 *   `MusicRepository.tracksByAlbum` (data/MusicRepository.kt) output, sorted by
 *   [normalizedDiscNumber] → `trackNumber` → title, so within-disc order is
 *   track-number order.
 * - Empty input yields an empty list.
 *
 * ## Header suppression
 * A single-disc album (exactly one distinct disc — including the all-null case, which
 * collapses to disc 1) returns a single [DiscGroup]. The caller renders a "DISC n"
 * subheader **only when [DiscGroup] count > 1**, so a single-disc album shows no lone
 * "DISC 1" header (flat list preserved). See [hasMultipleDiscs].
 *
 * Pure / Compose-free — unit-tested at the JVM level (`AlbumDetailDiscGroupTest`); the
 * LazyColumn interleaving that consumes it is the same Compose-harness-blocked boundary
 * as the re-anchor rendering.
 */
internal fun groupTracksByDisc(tracks: List<Song>): List<DiscGroup> =
    tracks.groupBy { normalizedDiscNumber(it.discNumber) }
        .entries
        .sortedBy { it.key }
        .map { DiscGroup(it.key, it.value) }

/**
 * `true` when [groups] spans more than one disc — the predicate that gates whether the
 * album-detail list renders per-disc "DISC n" subheaders. A single-disc album (or an
 * all-null-disc album collapsing to disc 1) renders no lone "DISC 1" header.
 */
internal fun hasMultipleDiscs(groups: List<DiscGroup>): Boolean = groups.size > 1

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumDetailScreen(
    album: AlbumSummary,
    tracks: List<Song>,
    currentPlayingUri: String?,
    // Section-scoped playback. Third argument is the queue scope-label OVERRIDE: `null` on a
    // Flat album (single implicit section — caller falls back to `album.albumName`), the
    // section's own `formatFidelityValue` string on a split album (the dispatched queue and
    // its scope label always name the same one section). The second argument is that section's
    // own track list ([RenderSection.tracks]) — the flat album list on Flat, never anything
    // else on split.
    onTrackTap: (Song, List<Song>, String?) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    // Per-section play/shuffle, wired only when the album is split ([RenderSection.headerLabel] non-null).
    // Nullable/default-null so existing previews/tests/callers compile unchanged; the real MainActivity call site wires both.
    onPlaySection: ((List<Song>, String) -> Unit)? = null,
    onShuffleSection: ((List<Song>, String) -> Unit)? = null,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    // Album-level pressing-provenance read, keyed on
    // album.albumId, resolved via a produceState below. Nullable/default-null so all
    // existing callsites (previews, tests) compile unchanged; when null, the Charta summons
    // to a bare (all-absent) reveal rather than crashing. Wired at the MainActivity call site
    // to viewModel::albumChartaProvenance.
    albumChartaProvenanceProvider: (suspend (Long) -> AlbumChartaProvenance?)? = null,
    onBack: () -> Unit,
) {
    var contextMenuSongId by remember { mutableStateOf<Long?>(null) }
    val voxDims = LocalVoxDimensions.current

    // Density refinement: AlbumDetailScreen
    // already reads its OWN pane width for free (LocalVoxDimensions is pane-scoped)
    // — a Library left pane at the flagship 1280dp/0.56 split classifies
    // XLarge (~716dp), wider than any phone this screen was tuned against. The
    // refinement is DENSITY ONLY: step albumDetailHeroFraction one rung further down
    // the existing Compact 0.62 / Regular 0.58 / Large 0.54 cadence, and tighten the
    // hero-region spacer scale, so the hero + header don't read sparse in the wider
    // pane. No bucket-table edit (those stay identity-locked) — this is a
    // consuming-site-only read of voxDims.screenClass, same idiom as any other
    // bucket branch in this file.
    val isWideDetailPane = voxDims.screenClass == VoxScreenClass.XLarge ||
        voxDims.screenClass == VoxScreenClass.XXLarge
    val heroFraction = if (isWideDetailPane) {
        (voxDims.albumDetailHeroFraction - 0.04f).coerceAtLeast(0.30f)
    } else {
        voxDims.albumDetailHeroFraction
    }
    val heroSpacerScale = if (isWideDetailPane) 0.75f else 1f

    // Scroll-in-bounds across a mid-flight album re-split. The caller (AlbumDetailRoute) RE-ANCHORS this screen
    // to a successor album when the route id is retired by a re-split; the successor's track
    // list is typically SHORTER (e.g. a 30-track merge splits to 15). A single un-keyed
    // LazyListState retains its scroll INDEX — index 28 in the old list is out of bounds in
    // the 15-track successor → snap/clip. Keying the state on [album.albumId] mints a fresh
    // scroll state on re-anchor (scroll resets to top, in-bounds by construction) — the
    // generation-keyed LazyListState idiom. Identity-stable re-emissions of the SAME album
    // (override writes, canonical-preference flips) keep the same key, so ordinary scroll
    // retention is preserved; only a genuine re-anchor resets it. This scroll-to-top-on-re-anchor
    // is correct-by-construction (keyed `remember` re-inits its value when [album.albumId]
    // changes → fresh state at index 0, always in-bounds against the shorter successor). That
    // rendering-boundary guarantee is what the instrumented `AlbumDetailReanchorComposeTest`
    // witnesses.
    val listState = remember(album.albumId) { LazyListState() }
    // Hero-art flash guard (Seam C). Coil keys its memory cache on the model value; a
    // re-anchor swaps [album.albumArtUri] to the successor's URI, which — even when the
    // cover bytes are identical — is a different cache key and triggers a placeholder flash.
    // Retain the last non-blank URI and only adopt a new one when it is itself non-blank, so
    // a transient null/blank during the re-split window never blanks the hero to the
    // placeholder. (A genuinely different cover still swaps once the successor URI resolves.)
    // The retain reducer is the extracted, unit-proven [stableHeroArtUri] top-level function.
    var stableHeroArtUri by remember { mutableStateOf(album.albumArtUri) }
    LaunchedEffect(album.albumArtUri) {
        stableHeroArtUri = stableHeroArtUri(stableHeroArtUri, album.albumArtUri)
    }
    // Suspend per-row title marquees during a fling AND for a settle window after the list
    // stops, so re-arming never collides with the
    // stretch-overscroll recede and freezes it. See rememberDebouncedMarqueeActive / registry.T2b.
    val marqueeActive = rememberDebouncedMarqueeActive(listState)

    // chartaOpen: rememberSaveable so a rotation / resize / process-death while
    // the Charta is open does not silently reset it to closed.
    var chartaOpen by rememberSaveable { mutableStateOf(false) }
    // Latest-value snapshot for the long-lived gesture loop (which is keyed on Unit so it
    // survives the chartaOpen flip mid-gesture — see the gesture block below).
    val chartaOpenLatest = rememberUpdatedState(chartaOpen)
    // Reduce-motion: the same single-key TRANSITION_ANIMATION_SCALE == 0f read Now Playing's
    // Charta performs (NowPlayingScreen.kt:1453) — parity, collapses the reveal to an
    // instant snap.
    val chartaContext = LocalContext.current
    val reduceMotion = remember(chartaContext) {
        Settings.Global.getFloat(
            chartaContext.contentResolver,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            1f,
        ) == 0f
    }
    // Album-level provenance, keyed on album.albumId — restarts on a mid-flight album
    // re-anchor exactly as listState / stableHeroArtUri do, so a re-split never renders the
    // prior album's papers beside the successor's art.
    val chartaProvenance by produceState<AlbumChartaProvenance?>(
        initialValue = null,
        key1 = album.albumId,
    ) {
        value = albumChartaProvenanceProvider?.invoke(album.albumId)
    }
    // System-back dismisses the Charta before leaving the screen; inert when closed.
    BackHandler(enabled = chartaOpen) { chartaOpen = false }

    // Detection (pure) is keyed on `tracks` itself — NEVER on `album.albumId` / `effectiveAlbumId`.
    // The caller's `tracks` value is
    // already re-anchor-coherent (MainActivity's own
    // `remember(effectiveAlbumId, libraryFeedSongs)`), so keying on it here stays coherent
    // across a mid-flight re-split without a second, independently-keyed `remember` that
    // could go stale relative to it. Hoisted to Composable scope (not inside the
    // LazyListScope content lambda below, which is not itself @Composable).
    val plan = remember(tracks) { sectionPlan(tracks) }
    // Sections-outer render plan (see AlbumSectionRender.kt). A Flat plan
    // yields exactly one section with no header, walking the SAME disc-grouping code path
    // as an unsplit album always has — single-section render ≡ the plain render is a structural
    // guarantee rather than an assumption: there
    // is no separate "flat" branch to diverge from the split one.
    val sections = remember(tracks, plan) { renderSections(plan, tracks) }

    // The list stays scrollable while the Charta is open (a frozen
    // list reads as broken). The reveal is painted on the hero-art
    // tile, itself a LazyColumn item, so it scrolls WITH the cover as a natural part of the
    // content; the cover's own drag gesture (below) still opens (downward) and dismisses
    // (upward / tap / back). Dragging on the track rows scrolls the list normally.
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
    ) {
        // Screen-anchor header at top of LazyColumn. Hoisted
        // above the hero art so the album name + back glyph anchor the screen canonically.
        // With the header at canonical top position, the universal tiered cascade is the right
        // behavior (no lockAtFloor) so long album names marquee at Tier 2 instead of being floor-locked.
        item(key = "header_nav") {
            VoxScreenHeader(
                title = album.albumName,
                onBack = onBack,
            )
            Spacer(modifier = Modifier.height(voxDims.spacerLg * heroSpacerScale))
        }

        item(key = "header_art") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Hero art container — bucket-aware fraction (registry.S1).
                // Fractions: Compact 0.62f / Regular 0.58f / Large 0.54f — art breathes
                // relatively less of the canvas as canvas grows. Named field in VoxDimensions.
                // In a wide (XLarge+) pane heroFraction steps one further
                // rung down this cadence — see the site-local computation above.
                Box(
                    modifier = Modifier
                        .fillMaxWidth(heroFraction)
                        .aspectRatio(1f)
                        // ── Art-tile commit-then-swallow gesture ──
                        // On ONLY the hero-art tile. A single LONG-LIVED loop (`pointerInput(Unit)` —
                        // NOT keyed on chartaOpen, so it survives the open/dismiss flip mid-gesture
                        // and never restart-stalls on `awaitFirstDown`).
                        // Reads at PointerEventPass.Main; the branch is decided by the chartaOpen
                        // value SNAPSHOT at gesture start (`chartaOpenLatest.value`), so one swipe
                        // does exactly one thing:
                        //  - Closed at start: consume NOTHING while accumulating (the ancestor
                        //    LazyColumn scrolls the raw deltas — list stays scrollable); at
                        //    accumulated > +80f, open + `committed`.
                        //  - Open at start: SWALLOW the stroke (consume every change) so an upward
                        //    dismiss does not leak into a list scroll;
                        //    at accumulated < -80f, dismiss + `committed`.
                        // Once `committed`, the rest of the SAME finger-stroke is swallowed and inert
                        // — the stroke is atomic (one action, fully consumed), closing the mid-drag
                        // leak. ±80f accumulate-then-commit (NOT slop) is jitter-tolerant, reusing
                        // the player-face idiom (NowPlayingScreen.kt:1970-2005). NOT
                        // detectVerticalDragGestures.
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                var accumulated = 0f
                                var committed = false
                                val openAtStart = chartaOpenLatest.value
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    val change = event.changes.firstOrNull() ?: break
                                    if (!change.pressed) break
                                    if (committed) {
                                        // stroke already acted — swallow the remainder so it
                                        // cannot leak into a list scroll after open/dismiss.
                                        change.consume()
                                        continue
                                    }
                                    accumulated += change.positionChange().y
                                    if (!openAtStart) {
                                        // closed: consume nothing until the downward commit —
                                        // the ancestor LazyColumn scrolls the raw deltas.
                                        if (accumulated > 80f) {
                                            chartaOpen = true
                                            committed = true
                                            change.consume()
                                        }
                                    } else {
                                        // open: swallow the cover stroke so dismiss never leaks
                                        // to the list; dismiss past -80f.
                                        change.consume()
                                        if (accumulated < -80f) {
                                            chartaOpen = false
                                            committed = true
                                        }
                                    }
                                }
                            }
                        },
                ) {
                    coil3.compose.SubcomposeAsyncImage(
                        // Seam C flash guard: the last non-blank URI, not the raw
                        // per-recomposition album.albumArtUri, so a re-anchor's transient
                        // null/blank never blanks the hero to its placeholder.
                        model = stableHeroArtUri,
                        contentDescription = album.albumName,
                        contentScale = ContentScale.Crop,
                        loading = { HeroArtPlaceholder() },
                        error = { HeroArtPlaceholder() },
                        modifier = Modifier
                            .fillMaxSize()
                            // Clip the
                            // bitmap to the same rounded corner as the auramite border + background,
                            // so the square art does not poke its corners past the rounded golden
                            // frame. Every sibling artwork surface clips (CantorObscuraPanel.kt:420,
                            // AlbumArtVignette.kt:115).
                            .clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))
                            // A3: auramiteBorderArtwork replaces the raw 0.5.dp DimWhite border
                            // (registry.O1). Corner matches the clip above + bg below.
                            .auramiteBorderArtwork()
                            // sub-bucket aesthetic sentinel — physical-sleeve corner radius.
                            // Named constant, not a raw 12.dp literal (one named, not one named + one raw).
                            .background(MatteBlack, RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp)),
                    )

                    // A5: Radial vignette — MatteBlack at corners, transparent at centre.
                    // Pure depth register; no palette extraction. Applied as a sibling Box
                    // sized to the art via matchParentSize.
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(
                                Brush.radialGradient(
                                    0.0f to MatteBlack.copy(alpha = 0f),
                                    0.7f to MatteBlack.copy(alpha = 0f),
                                    1.0f to MatteBlack.copy(alpha = 0.15f),
                                )
                            ),
                    )

                    // ── Tile-confined reveal ──
                    // Sits on top of the art + vignette, sized to the square tile via
                    // matchParentSize. Its own Transition/progress; reuses shared primitives
                    // (blurredAlphaLayer, gradient scrim, clipRect sweep) — Now Playing's private
                    // ChartaReveal is NOT mutated. Rest-closed it removes itself from
                    // composition so the tile gesture beneath it is unobstructed.
                    AlbumChartaReveal(
                        open = chartaOpen,
                        album = album,
                        provenance = chartaProvenance,
                        albumArtUri = stableHeroArtUri,
                        reduceMotion = reduceMotion,
                        onDismiss = { chartaOpen = false },
                        modifier = Modifier.matchParentSize(),
                    )
                }

                // A1: MatteBlack falloff beneath the hero art — sleeve resting on a surface.
                // Sibling in Column directly below the art container; Column's
                // CenterHorizontally alignment centres it on the same axis as the art.
                Box(
                    modifier = Modifier
                        .fillMaxWidth(heroFraction)
                        .height(voxDims.spacerLg * heroSpacerScale)
                        .background(
                            Brush.verticalGradient(
                                0.0f to MatteBlack.copy(alpha = 0f),
                                0.8f to MatteBlack,
                            )
                        ),
                )
            }
        }

        item(key = "header_meta") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // VoxScreenHeader is hoisted to the header_nav item at top of LazyColumn; header_meta hosts metadata + actions only.

                // Geometric Canon II.3: artistNameDeltaSp applied to artist text.
                // Base titleMedium = 18sp (Type.kt); delta 0/0/+1 for C/R/L buckets.
                Text(
                    text = album.artistName,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = (18 + voxDims.artistNameDeltaSp).sp,
                    ),
                    color = DimWhite,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(modifier = Modifier.height(voxDims.spacerXs * heroSpacerScale))

                Text(
                    text = "${album.trackCount} ${if (album.trackCount == 1) "track" else "tracks"} · ${formatAlbumDuration(album.totalDurationMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = 0.7f),
                )

                Spacer(modifier = Modifier.height(voxDims.spacerSm * heroSpacerScale))

                // sub-bucket aesthetic sentinel — zone divider hairline (info → action)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .background(DimWhite.copy(alpha = 0.08f)),
                )

                Spacer(modifier = Modifier.height(voxDims.spacerSm * heroSpacerScale))

                // Play All / Shuffle All — SUPPRESSED when the album is split: a single "play everything" would
                // queue every quality copy back-to-back; the listener picks a section instead,
                // via that section's own play/shuffle (rendered in its header below).
                // showAlbumLevelActions is `true` for every Flat album (the overwhelming
                // default), so this Row renders exactly as an unsplit album always has.
                if (showAlbumLevelActions(sections)) {
                    Row(
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onPlayAll) {
                            Icon(Icons.Filled.PlayArrow, "Play All", tint = WarmWhiteAccent)
                        }
                        IconButton(onClick = onShuffleAll) {
                            Icon(Icons.Filled.Shuffle, "Shuffle All", tint = WarmWhiteAccent)
                        }
                    }
                }
            }
        }

        // sub-bucket aesthetic sentinel — zone divider hairline (action → tracks).
        // SUPPRESSED when the (sole, Flat) section shows disc headers — its own leading
        // hairline (rendered by its "DISC 1" header below) sits immediately after this
        // point, so an unconditional divider here would double the hairline around "DISC 1"
        // — AND suppressed unconditionally when split, because the first quality section's
        // own header always renders its own leading hairline in that position. See [suppressTracksDivider].
        if (!suppressTracksDivider(sections)) {
            item(key = "tracks_divider") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = voxDims.horizontalPadding)
                        .height(0.5.dp)
                        .background(DimWhite.copy(alpha = 0.08f)),
                )
                Spacer(modifier = Modifier.height(voxDims.spacerSm))
            }
        }

        // Track list — the canonical AlbumTrackRow (registry.T1/T2b): an
        // album-internal track index is structurally distinct from the catalog row
        // (SongItem) — thumbnail + artist columns are redundant here (the hero art already
        // crowns the screen). AlbumTrackRow is the promoted, generalized form of the
        // Cantor's ObscuraTrackRow, shared by both surfaces.
        //
        // Playing-state indicator: AlbumTrackRow uses the shared row's color-only
        // affordance (WarmWhiteAccent title, no bar).
        //
        // Sections-outer / discs-inner. [sections] is
        // ALWAYS exactly one Flat section on an unsplit album (the overwhelming default),
        // so this `forEach` walks precisely one iteration whose body is the plain
        // disc-grouping render — that identity, not a runtime branch, is
        // what keeps an unsplit album's render unchanged. Per-disc subheaders still nest inside each section; a
        // section spanning only one disc renders no lone "DISC 1" header
        // ([RenderSection.showDiscHeaders]).
        sections.forEach { section ->
            // Quality-label section header — ONLY rendered for a split album
            // ([RenderSection.headerKey] is null on the Flat section). Label is the
            // verbatim witnessed `formatFidelityValue` string (never a synthesized
            // "Copy N"); reuses the same VoxScreenHeader(lockAtFloor)
            // + hairline idiom as the disc subheader below rather than inventing new
            // chrome.
            val sectionHeaderKey = section.headerKey
            if (sectionHeaderKey != null && section.headerLabel != null) {
                item(key = sectionHeaderKey) {
                    // Fidelity accent differentiates section tier
                    // from nested disc tier — Neutral (below) would render this bar flat-weight
                    // identical to a nested "DISC n" header, losing the tier distinction.
                    VoxScreenHeader(
                        title = section.headerLabel,
                        lockAtFloor = true,
                        accent = HeaderAccent.Fidelity,
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    // Per-section play/shuffle — the split album's
                    // per-virtual-album counterpart to the suppressed album-level Row above.
                    // Same PlayArrow/Shuffle icons, same WarmWhiteAccent tint — no new chrome.
                    // Dispatches [section.tracks] with [section.headerLabel] as the queue
                    // scope label (this section's list, this section's label, never
                    // the interleaved flat pile). Guarded on the callbacks being provided so
                    // previews/tests that omit them compile and render header-only.
                    if (onPlaySection != null || onShuffleSection != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            onPlaySection?.let { playSection ->
                                IconButton(onClick = { playSection(section.tracks, section.headerLabel) }) {
                                    Icon(
                                        Icons.Filled.PlayArrow,
                                        "Play ${section.headerLabel}",
                                        tint = WarmWhiteAccent,
                                    )
                                }
                            }
                            onShuffleSection?.let { shuffleSection ->
                                IconButton(onClick = { shuffleSection(section.tracks, section.headerLabel) }) {
                                    Icon(
                                        Icons.Filled.Shuffle,
                                        "Shuffle ${section.headerLabel}",
                                        tint = WarmWhiteAccent,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = voxDims.horizontalPadding)
                            .height(0.5.dp)
                            .background(DimWhite.copy(alpha = 0.08f)),
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerSm))
                }
            }

            section.discGroups.forEach { group ->
                if (section.showDiscHeaders) {
                    // Namespaced header key — [RenderSection.discHeaderKey] keeps
                    // the legacy "disc_header_$n" form when Flat and namespaces
                    // by sectionIndex ("disc_$sectionIndex_$n") when split, so no two
                    // disc headers can collide across sections and cannot collide with a
                    // Long track id (String vs Long) or a "section_header_"-prefixed key.
                    item(key = section.discHeaderKey(group.discNumber)) {
                        // registry.H4 in-list section-divider: VoxScreenHeader(lockAtFloor=true)
                        // locks floor-size Tier 0 for uniform in-list rhythm (short-circuits the
                        // greedy-upward search + inter-tier cascade). Precedent: SettingsScreen
                        // SectionHeader. registry.H9: below-lux spacing is the caller's — the
                        // in-list branch uses spacerSm, tighter than the
                        // screen-title spacerLg used by header_nav above.
                        VoxScreenHeader(title = "DISC ${group.discNumber}", lockAtFloor = true)
                        Spacer(modifier = Modifier.height(voxDims.spacerSm))
                        // Reuse the existing 0.5.dp hairline (DimWhite alpha 0.08f, bucket-aware
                        // horizontalPadding) — the same zone-divider sentinel used at the
                        // action→tracks seam above. Do not invent a new divider form.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = voxDims.horizontalPadding)
                                .height(0.5.dp)
                                .background(DimWhite.copy(alpha = 0.08f)),
                        )
                        Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    }
                }
                items(group.tracks, key = { it.id }) { song ->
                    Box {
                        AlbumTrackRow(
                            track = song,
                            isCurrentlyPlaying = song.uri == currentPlayingUri,
                            // Track-tap queues
                            // exactly THIS section's tracks ([section.tracks]) with THIS
                            // section's scope-label override ([section.headerLabel], `null`
                            // on Flat). On a Flat album `section.tracks` equals the full
                            // `tracks` list — the plain dispatch is a special case of
                            // this one, not a divergent branch.
                            onTrackTap = { onTrackTap(song, section.tracks, section.headerLabel) },
                            marqueeActive = marqueeActive,
                            // Per-track fidelity stamp inline before duration; the per-cohort "footnote" lives where the eye already is.
                            trackFidelity = remember(song) { AlbumFidelityClassifier.trackFidelity(song) },
                            onLongClick = { contextMenuSongId = song.id },
                        )
                        if (contextMenuSongId == song.id) {
                            TrackContextMenu(
                                expanded = true,
                                onDismiss = { contextMenuSongId = null },
                                onPlay = { onTrackTap(song, section.tracks, section.headerLabel) },
                                onPlayNext = { onPlayNext?.invoke(listOf(song)) },
                                onAddToQueue = { onAppendToQueue?.invoke(listOf(song)) },
                                onAddToPlaylist = onAddToPlaylist?.let { cb -> { cb(listOf(song)) } },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroArtPlaceholder() {
    VinylGroovePlaceholder(
        modifier = Modifier.fillMaxSize(),
        cornerRadius = 12f,
    )
}

/**
 * Tile-confined album-Charta reveal. The album-level
 * companion to Now Playing's `ChartaReveal` — same treatment (blur rise + downward scrim +
 * clipRect text sweep) WITHIN the hero-art square bounds, never a full-screen overlay.
 *
 * **Parallel local reveal, not a reuse of Now Playing's private `ChartaReveal`**: it
 * owns its own [updateTransition]/progress and reuses only the SHARED primitives
 * ([blurredAlphaLayer], the gradient scrim, the draw-phase [clipRect], [auramiteBorderArtwork],
 * [ARTWORK_PANEL_CORNER_RADIUS_DP]). Shell-extraction into one shared reveal is deferred to a
 * rule-of-three (a second consumer does not yet justify refactoring the shipping surface).
 *
 * Content is [AlbumChartaRows] (album-level rows), wrapped in `rememberScrollState()` +
 * `verticalScroll` + `verticalScrollbar` (overflow floor — re-implemented local plumbing,
 * so a fully-tagged album at large fontScale on Compact-Short does not clip identifying rows off
 * the smaller album tile). `reduceMotion` collapses the transition to an instant `snap()`.
 *
 * Rest-closed (`!targetState && progress <= 0f`), the reveal removes itself from composition so
 * the tile gesture beneath it is unobstructed — mirrors `ChartaReveal`'s own composition guard.
 * When open, a tap anywhere on the revealed tile dismisses ([onDismiss]) — the upward-swipe
 * dismiss lives on the tile gesture in [AlbumDetailScreen].
 */
@Composable
private fun AlbumChartaReveal(
    open: Boolean,
    album: AlbumSummary,
    provenance: AlbumChartaProvenance?,
    albumArtUri: String?,
    reduceMotion: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val transition = updateTransition(targetState = open, label = "albumChartaReveal")
    val progress by transition.animateFloat(
        transitionSpec = {
            if (reduceMotion) snap() else tween(durationMillis = 450, easing = EaseInOutCubic)
        },
        label = "albumChartaProgress",
    ) { isOpen -> if (isOpen) 1f else 0f }

    if (transition.targetState || progress > 0f) {
        BoxWithConstraints(
            // Clip + auramiteBorderArtwork(alpha = progress) mirrors CantorObscuraPanel /
            // ChartaReveal's clip-then-border pairing; the border fades in/out coincident with
            // the reveal so there is no pop at completion nor a static border over un-revealed art.
            modifier = modifier
                .clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))
                .auramiteBorderArtwork(alpha = progress)
                .then(
                    if (open) {
                        Modifier.pointerInput(Unit) { detectTapGestures { onDismiss() } }
                    } else {
                        Modifier
                    },
                ),
        ) {
            val density = LocalDensity.current
            val voxDims = LocalVoxDimensions.current

            // Own fixed maxBlurDp — visually matched to Now Playing's ChartaReveal
            // (NowPlayingScreen.kt:3708) but computed independently: kept-in-sync-by-hand,
            // a rule-of-three extraction would unify the two. Only alpha animates (fixed
            // radius satisfies blurredAlphaLayer's own >=0.5f guard).
            val panelMinDimen = minOf(maxWidth, maxHeight)
            val maxBlurDp = (panelMinDimen.value * 0.065f).coerceIn(8f, 48f).dp
            val maxBlurPx = with(density) { maxBlurDp.toPx() }

            // Layer 1 — blurred album-art copy (API 31+), alpha rises with progress.
            if (albumArtUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val context = LocalContext.current
                val artworkRequest = remember(albumArtUri) {
                    ImageRequest.Builder(context).data(albumArtUri).allowHardware(false).build()
                }
                val painter = rememberAsyncImagePainter(model = artworkRequest)
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blurredAlphaLayer(blurRadiusPx = maxBlurPx, alpha = progress),
                )
            }

            // Layer 2 — sweep scrim (draw-time gradient, no RenderNode); stops animate downward.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to MatteBlack.copy(alpha = 0.95f * progress),
                            (0.55f * progress).coerceIn(0f, 1f) to MatteBlack.copy(alpha = 0.88f * progress),
                            (0.85f * progress + 0.15f).coerceIn(0f, 1f) to MatteBlack.copy(alpha = 0.50f * progress),
                            1.0f to MatteBlack.copy(alpha = 0.20f * progress),
                        ),
                    ),
            )

            // Layer 3 — bibliographic rows, draw-phase clipRect reveal + overflow-scroll floor.
            val chartaScroll = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // Scroll INDICATOR removed — no "more below" hint; scroll STAYS (tags stay
                    // reachable), only the gutter indicator is gone. Mirrors the
                    // Now-Playing Charta.
                    .padding(horizontal = voxDims.spacerMd, vertical = voxDims.spacerMd)
                    .verticalScroll(chartaScroll)
                    .drawWithContent {
                        clipRect(
                            left = 0f,
                            top = 0f,
                            right = size.width,
                            bottom = size.height * progress,
                        ) {
                            this@drawWithContent.drawContent()
                        }
                    },
                verticalArrangement = Arrangement.Top,
            ) {
                // Album masthead — the papers' spine, always present (provenance tags are sparse on most
                // albums, so without it the reveal would be near-blank + bottom-clustered). The
                // metadata block behind the
                // reveal is occluded while the papers are open, so the album's identity is
                // restated here. Top-anchored so it unfurls from the top with the clipRect
                // sweep rather than stranding a few rows at the bottom.
                if (album.albumName.isNotBlank()) {
                    Text(
                        text = album.albumName,
                        style = MaterialTheme.typography.titleMedium,
                        color = SoftWhite,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (album.artistName.isNotBlank()) {
                    Text(
                        text = album.artistName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = buildString {
                        album.year?.let { append(it).append(" · ") }
                        append(album.trackCount)
                        append(if (album.trackCount == 1) " track · " else " tracks · ")
                        append(formatAlbumDuration(album.totalDurationMs))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = 0.7f),
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.height(voxDims.spacerSm))
                AlbumChartaRows(provenance = provenance, reduceMotion = reduceMotion)
            }
        }
    }
}
