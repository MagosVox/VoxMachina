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

import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.ui.unit.em
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.util.formatDb
import com.voxmachinaaudio.player.ui.util.formatTrackDuration
import com.voxmachinaaudio.player.ui.util.LocalNowPlayingBudget
import com.voxmachinaaudio.player.ui.verse.VerseFeed
import com.voxmachinaaudio.player.ui.verse.VerseOverlay
import com.voxmachinaaudio.player.ui.verse.VerseSubstrateLayer
import com.voxmachinaaudio.player.ui.verse.VerseTrackRef
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.shareLifted
import com.voxmachinaaudio.player.ui.util.resolveNowPlayingBudget
// Pure decision layer, Compose-free (no JVM test drives a pager drag): the settle-dispatch
// decision and the five-slot derivation live in ProcessionLogic.kt and are exhaustively
// unit-tested there. The imports below cover the five-slot derivation, the settle-dispatch
// and the queue-open derived clamp.
import com.voxmachinaaudio.player.ui.util.PROCESSION_CENTER_PAGE
import com.voxmachinaaudio.player.ui.util.SettleAction
import com.voxmachinaaudio.player.ui.util.deriveProcessionWindow
import com.voxmachinaaudio.player.ui.util.isLandscapeShaped
import com.voxmachinaaudio.player.ui.util.settleAction
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.ui.util.HEADER_TOP_INSET_DP
import com.voxmachinaaudio.player.ui.util.INLINE_HEADER_DP
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.LANDSCAPE_TOP_BREATH_DP
import com.voxmachinaaudio.player.ui.util.NowPlayingTextHeights
import com.voxmachinaaudio.player.ui.util.OUTER_BOTTOM_PAD_DP
import com.voxmachinaaudio.player.ui.util.READOUT_LINE_GAP_DP
import com.voxmachinaaudio.player.ui.util.READOUT_MIN_DP
import com.voxmachinaaudio.player.ui.util.READOUT_TOP_SPACER_DP
import com.voxmachinaaudio.player.ui.util.TIMES_ROW_GAP_DP
import com.voxmachinaaudio.player.ui.util.TITLE_ARTIST_GAP_DP
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.material3.Typography
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import com.voxmachinaaudio.player.ui.util.QUEUE_OPEN_ART_SCALE_FLOOR
import com.voxmachinaaudio.player.ui.util.queueOpenArtScale
import com.voxmachinaaudio.player.ui.util.queueOpenRailHeightDp
import com.voxmachinaaudio.player.ui.util.tabletLandscapeQueueOpenArtScaleFloor
import com.voxmachinaaudio.player.ui.components.GatedMenuItem
import com.voxmachinaaudio.player.ui.components.BarcodeSymbologyDispatch
import com.voxmachinaaudio.player.ui.components.PressingBarcodeGlyph
import com.voxmachinaaudio.player.ui.components.dispatchBarcodeSymbology
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import android.view.HapticFeedbackConstants
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.absoluteValue
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import android.provider.Settings
import androidx.compose.ui.platform.LocalContext
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.effectiveAlbumArtist
import com.voxmachinaaudio.player.data.normalizedDiscNumber
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.ui.components.AlbumArtVignette
import com.voxmachinaaudio.player.ui.components.cantorModernLayerAlphas
import com.voxmachinaaudio.player.ui.components.rememberCantorProgress
import com.voxmachinaaudio.player.ui.components.groupFadeAlphas
import com.voxmachinaaudio.player.ui.components.ARTWORK_PANEL_CORNER_RADIUS_DP
import com.voxmachinaaudio.player.ui.components.CantorDissolution
import com.voxmachinaaudio.player.ui.components.blurredAlphaLayer
import com.voxmachinaaudio.player.ui.components.rackFocusMiddleAlpha
import com.voxmachinaaudio.player.ui.components.resolveVignetteAlphaFromScrim
import com.voxmachinaaudio.player.ui.components.legacyCurtainScrimAlpha
import com.voxmachinaaudio.player.ui.components.CantorMode
import com.voxmachinaaudio.player.ui.components.CantorObscuraPanel
import com.voxmachinaaudio.player.ui.components.albumLookup
import com.voxmachinaaudio.player.ui.components.artistLookup
import com.voxmachinaaudio.player.ui.components.AmbientBackground
import com.voxmachinaaudio.player.ui.components.AmbientStyle
import com.voxmachinaaudio.player.ui.components.ambientScrimFloor
import com.voxmachinaaudio.player.ui.components.QueueRail
import com.voxmachinaaudio.player.ui.components.RenderPipelineCard
import com.voxmachinaaudio.player.ui.components.PipelineCard
import com.voxmachinaaudio.player.ui.components.VoxAphorism
import com.voxmachinaaudio.player.ui.components.HairlineTickHeight
import com.voxmachinaaudio.player.ui.components.drawHairlineSlider
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.components.auramiteBorderArtwork
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import androidx.compose.ui.tooling.preview.Preview
import com.voxmachinaaudio.player.data.sanctum.quantizeBpStreakToNotch
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.KindledApex
import com.voxmachinaaudio.player.ui.theme.BadgeLosslessProcessing
import com.voxmachinaaudio.player.ui.theme.BadgeDspActive
import com.voxmachinaaudio.player.ui.theme.BadgeDsdModulated
import com.voxmachinaaudio.player.ui.theme.BadgeHeretical
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.diagnostics.witnessesNativeDsd
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel
import com.voxmachinaaudio.player.ui.components.LuminousChevron
import com.voxmachinaaudio.player.ui.components.LuminousHushAndGrain
import com.voxmachinaaudio.player.ui.components.LuminousLight
import com.voxmachinaaudio.player.ui.components.rememberCoverThreadColours
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion
import com.voxmachinaaudio.player.ui.components.LuminousLitBackground
import com.voxmachinaaudio.player.ui.components.LuminousPalette
import com.voxmachinaaudio.player.ui.components.LuminousStage
import com.voxmachinaaudio.player.ui.components.LuminousStageSignals
import com.voxmachinaaudio.player.ui.components.SoundingLineBand
import com.voxmachinaaudio.player.ui.components.LuminousVariant
import com.voxmachinaaudio.player.ui.components.rememberCogKinematics
import com.voxmachinaaudio.player.ui.components.CHEVRON_GLYPH_SIZE
import com.voxmachinaaudio.player.ui.components.ChevronBelowSeekbar
import com.voxmachinaaudio.player.ui.components.LANDSCAPE_TRANSPORT_DROP
import com.voxmachinaaudio.player.ui.components.floatBelowContentInHost
import com.voxmachinaaudio.player.ui.components.NO_VERSE_HOST
import com.voxmachinaaudio.player.ui.components.stageZoneBottomPx
import com.voxmachinaaudio.player.ui.components.widenedRingPx
import com.voxmachinaaudio.player.ui.components.stageZoneInHost
import com.voxmachinaaudio.player.ui.components.summonOnDown
import com.voxmachinaaudio.player.ui.components.swallowPresses
import com.voxmachinaaudio.player.ui.components.luminousStageGestures
import com.voxmachinaaudio.player.ui.components.rememberLuminousControlsState
import com.voxmachinaaudio.player.ui.util.rememberSleepTimerRemainingMs
import com.voxmachinaaudio.player.service.SleepTimerState
import com.voxmachinaaudio.player.data.matchesArtist
// Typed-reason copy flows via EngineError.summary, already built from
// ProbeFailureReason.userVisibleCopy() at QueueEventBridge.errorBuild sites.
// The existing DismissibleErrorBubble pipeline handles rendering, so no snackbar host
// imports are needed here.
import kotlin.math.absoluteValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

// ---- Display mapping ----

/**
 * The Now Playing screen's mutually-exclusive overlay surfaces. At most one is active at a
 * time; [openOverlay] is the sole writer that enforces this. `CHARTA` is opened by the
 * swipe-down gesture, via `openOverlay(Overlay.CHARTA)` in the vertical-drag handler.
 */
private enum class Overlay { QUEUE, CANTOR, PIPELINE, CHARTA, NONE }

private data class TrackDisplay(
    val id: Long,
    val title: String,
    val artist: String,
    val artworkUri: String?,
    /**
     * The track's uri string: the identity the verse
     * keys on, carried on the DISPLAYED record so it advances in the same staged rebind as the art
     * and title (the engine snapshot can lead the pager rebind during a manual-skip settle).
     */
    val trackKey: String,
)


private fun OneFilePlaybackRequest?.toDisplay(): TrackDisplay? {
    if (this == null) return null
    return TrackDisplay(id = id, title = displayName, artist = artist ?: "", artworkUri = albumArtUri, trackKey = trackKey)
}

/**
 * Returns sorted tracks for [albumId] from [allSongs], using the same sort order as
 * [albumLookup] — [normalizedDiscNumber] ascending then `trackNumber ?: Int.MAX_VALUE`
 * ascending. Both route through the SAME shared disc-fold, so a `DISCNUMBER=0` track sorts
 * into the disc-1 run identically here and in [albumLookup].
 *
 * Returns an empty list when no songs match the given [albumId] (data inconsistency;
 * the caller's album row should always have at least one track).
 *
 * Used by the album-row-tap mode swap: tapping an [ObscuraAlbumRow] in artist-mode commits a new album-mode state
 * directly, and this helper supplies the `obscuraAlbumTracks` field.
 *
 * **Explicit contract:**
 * 1. **Filter:** songs are filtered by `albumId == queryAlbumId` (exact equality on `Long`).
 * 2. **Sort order:** ascending by [normalizedDiscNumber], then ascending by
 *    `trackNumber ?: Int.MAX_VALUE` (null trackNumber sorts last within its disc).
 * 3. **Edge case:** `queryAlbumId == 0L` returns `emptyList()` (safety net; no
 *    `SOURCE_FILESYSTEM` row carries `albumId == 0L` —
 *    all niche-format songs receive a synthetic negative album ID at ingest time.
 *    The guard protects against Samsung OEM MediaStore corrupt rows where Android returns
 *    0L on null ALBUM_ID columns, and against any other edge-case 0L that may arise).
 *
 * @param albumId The target album's ID. `0L` returns an empty list (safety net only;
 *   see edge-case note above). Negative synthetic album IDs (niche-format SOURCE_FILESYSTEM
 *   songs) are valid and flow through correctly.
 * @param allSongs The full in-memory song snapshot from the ViewModel.
 */
private fun tracksForAlbum(albumId: Long, allSongs: List<Song>): List<Song> {
    if (albumId == 0L) return emptyList()
    return allSongs
        .filter { it.albumId == albumId }
        .sortedWith(compareBy({ normalizedDiscNumber(it.discNumber) }, { it.trackNumber ?: Int.MAX_VALUE }))
}

/**
 * The outcome of the ALBUM-mode Cantor auto-dismiss discriminant on a `current`
 * (playing album/artist) emission.
 *
 * Separates a GENUINE navigation-away (advance to a different album — the playing
 * track-id changed) from a mid-flight album RE-SPLIT (the playing track-id is unchanged,
 * only its `albumId` widened). The former dismisses the Cantor; the latter re-anchors it.
 */
internal enum class CantorAlbumReanchorDecision {
    /** Playing album unchanged from the anchor — no transition (same-album advance / churn). */
    STAY,

    /** Playing track-id unchanged but its `albumId` moved — a re-split; re-anchor in place. */
    REANCHOR,

    /** Playing track-id changed to a different album — genuine advance; dismiss the Cantor. */
    DISMISS,
}

/**
 * Pure decision function for the ALBUM-mode Cantor auto-dismiss/re-anchor discriminant.
 *
 * @param currentAlbumId the playing track's current `albumId` (from `current.first`), or null.
 * @param anchorAlbumId the Cantor's currently-anchored `obscuraTargetAlbumId`.
 * @param currentPlayingTrackId the playing track's id, or null when nothing is playing.
 * @param anchorTrackId the playing track-id captured at the last ALBUM anchor
 *   (`obscuraAnchorTrackId`), or null.
 *
 * Contract:
 * - albumId unchanged → [CantorAlbumReanchorDecision.STAY].
 * - albumId changed AND the playing track-id is unchanged (== the anchor track-id, both
 *   non-null) → [CantorAlbumReanchorDecision.REANCHOR] (mid-flight re-split).
 * - albumId changed AND the playing track-id differs (or either is null) →
 *   [CantorAlbumReanchorDecision.DISMISS] (genuine advance).
 */
internal fun decideCantorAlbumReanchor(
    currentAlbumId: Long?,
    anchorAlbumId: Long,
    currentPlayingTrackId: Long?,
    anchorTrackId: Long?,
): CantorAlbumReanchorDecision {
    if (currentAlbumId == anchorAlbumId) return CantorAlbumReanchorDecision.STAY
    val trackUnchanged =
        currentPlayingTrackId != null && currentPlayingTrackId == anchorTrackId
    return if (trackUnchanged) {
        CantorAlbumReanchorDecision.REANCHOR
    } else {
        CantorAlbumReanchorDecision.DISMISS
    }
}

// ---- NowPlayingScreen ----

/**
 * Artist-name tap sentinel set.
 *
 * When [song.artist.trim()] matches any entry in this set (case-insensitively), the
 * artist-name [Text] in [TrackTitleArtistPanel] carries NO [Modifier.clickable] and no
 * visual tap affordance. Tapping a VA/unknown artist to see "all tracks tagged with this
 * sentinel" is meaningless — these are ecosystem-conventional aggregation labels, not a
 * real artist identity.
 *
 * - `"Various Artists"`: broadest ecosystem convention (iTunes, Roon, MusicBrainz).
 * - `"Various"`: shorthand variant used by many taggers.
 * - `"VA"`: abbreviation used in electronic/DJ releases.
 * - `"<unknown>"`: fallback string written by Vox's own `MediaAnnalist` when
 *   no extractable artist tag is present.
 *
 * The check uses [String.trim] + [String.equals] with `ignoreCase = true`.
 * Declared file-level (not companion-object, not local) so it is auditable, importable by
 * tests without constructing a composable.
 */
internal val ARTIST_TAP_SENTINELS: Set<String> = setOf(
    "Various Artists",
    "Various",
    "VA",
    "<unknown>",
)

/**
 * Returns `true` when the artist string should suppress the artist-name tap entry point.
 *
 * Matches by [String.trim] then [String.equals] with `ignoreCase = true` against every
 * entry in [ARTIST_TAP_SENTINELS]. [artist] may be blank — blank strings never match a
 * sentinel but the caller's existing `isNotEmpty()` guard already excludes them from the
 * [Text] node entirely.
 */
internal fun isArtistTapSuppressed(artist: String): Boolean =
    ARTIST_TAP_SENTINELS.any { sentinel -> artist.trim().equals(sentinel, ignoreCase = true) }

/**
 * Full-screen now-playing surface: album art pager, track metadata, fidelity diagnostics,
 * queue browsing, pipeline inspector, and the polymorphic Cantor Obscura panel.
 *
 * @param viewModel Owns all playback and DSP state. Observed via [collectAsStateWithLifecycle].
 * @param modifier Optional layout modifier applied to the root surface.
 * @param onNavigateToAlbum Invoked when the listener taps the library affordance in ALBUM mode.
 *   Receives the target album's [Long] ID; caller is responsible for routing to the album-detail
 *   screen.
 * @param onNavigateToArtist Invoked when the listener taps the library affordance in ARTIST mode.
 *   Receives the raw artist name string; caller is responsible for
 *   `android.net.Uri.encode(name)` (path-segment-correct, percent-only) before embedding in a
 *   navigation route. Do NOT use `java.net.URLEncoder.encode` — it is a form-encoder
 *   (space→'+', '+'→'%2B') and the Nav-Compose path-segment decoder (`Uri.decode`,
 *   percent-only) cannot round-trip its output for names containing literal '+' chars
 *   ("Love Live Life+One": path segment →
 *   `Uri.encode`; query parameter → either encoder via Nav's `Uri.getQueryParameter`
 *   form-decode). The original cohort (AC/DC, Sunn O))), Godspeed You!
 *   Black Emperor) remains correctly handled by `Uri.encode`.
 * @param onAddCurrentSongToPlaylist Invoked when the listener taps the track title to add
 *   the currently-playing song to a playlist. Receives the resolved [Song] (looked up from
 *   the queue snapshot via the displayed track ID); caller is responsible for hoisting the
 *   `AddToPlaylistPickerWithPrompt` host. Mirrors the artist tap precedent at this site.
 *   Tap is sentinel-suppressed when the title
 *   string is blank.
 * @param embedded `true` when this screen is hosted as the Library two-pane's
 *   RIGHT pane (a detail pane beside the left-pane library nav), rather than as the
 *   standalone full-screen NowPlaying tab. Wired per the `SanctumScreen.previewMode`
 *   structural template: a trailing
 *   default-`false` param suppressing exactly FOUR chrome elements when `true` — the
 *   ambient background, the "+ VOX MACHINA +" wordmark, the collapse chevron, and
 *   the ambient-style picker (the collapse posture is
 *   additionally neutralized via `embeddedAwareCollapsed`, which pins the embedded
 *   pane expanded regardless of the standalone instance's shared collapse state).
 *   EVERYTHING else (cog, corona, sparks, queue rail, pipeline card, transport)
 *   stays live and unconditional. ZERO [PlaybackViewModel] contract change — this is
 *   a pure rendering-suppression flag, not a data-source swap (unlike `previewMode`,
 *   which is a sibling mechanism, not the same one).
 *   Default `false` renders byte-identically to the standalone screen.
 *   `embedded` ALSO feeds the layout budget —
 *   `resolveNowPlayingBudget(embedded = ...)` → `isTabletLandscape` ANDs `!embedded`
 *   first, so the tablet-landscape levers (fixed control scale, trimmed spacers) never
 *   reach the pane, whatever its geometry (INV-RT-7). This relies on the Library
 *   two-pane being the SOLE two-pane host of this screen: `MainActivity.kt` holds exactly
 *   two call sites — the Library right pane (`embedded = true`) and the standalone
 *   NowPlaying route (default `false`). Any new host that embeds this screen must pass
 *   `embedded = true`, or it inherits the standalone tablet-landscape budget.
 *
 * [verse] is the seam of the lyric band (section 4.5). A non-null
 * value (the debug harness's fixture feed) WINS. Otherwise, on the standalone screen
 * (`!embedded`) the screen builds its own ViewModel-backed [NowPlayingVerseFeed] (the
 * seek-display record is a screen-level `remember`, so the feed cannot be built outside it);
 * with no track, no lyrics, or a pane that is not standalone, nothing composes and the screen is
 * pixel-, semantics- and gesture-identical to the screen without the lyric band (INV-IV-4a). The embedded pane
 * never has a feed, supplied or built, and no read ever runs there (INV-RT-7).
 *
 * [bottomReach] is the height of the bottom bar's
 * footprint that the host's content Box has been extended over, and it is NONZERO ONLY in LUMINOUS on the standalone
 * overlay (and the 300 ms of its fade-out). It is the ONE bar-height value (the Scaffold's own `innerPadding.bottom`),
 * never measured a second time. The structure, chosen as the simplest that keeps every control inside its parents'
 * bounds (an unclipped parent does not stop a touch on a child drawn outside it; only a clip does, and among overlapping
 * siblings the hit order decides: proven by test; the in-bounds placement is lawful either way):
 *  - the root Box, the stage, its hush and grain, the lit cover and the mask simply span the taller area, so the
 *    Filament centres on the screen below the status bar and the Emblem keeps its 0.46 of that height;
 *  - the ART'S SOLVE is unchanged: `canvasHeightDp` is the taller `maxHeight` minus [bottomReach], which is exactly
 *    the height the solve saw before; the Column's trailing `Spacer(bottomReach)` takes the same height out of the
 *    weighted pager container, so the container, the art, the title block, the chevron's anchor (the seekbar's and
 *    the transport's measured rests) and the seekbar and transport at rest are placed exactly as before; the ambient
 *    background keeps its old box too;
 *  - the Column's own bounds reach the screen's bottom, so the seekbar and the transport wrapper (with the Closing
 *    Vigil countdown and the verse band that live in it) DESCEND by an `offset { }` placement within them: the
 *    footprint above the navigation inset, times `luminousProgress`, so they glide with the fade and never
 *    recompose per frame. The inset is READ (`WindowInsets.navigationBars`), never consumed a second time.
 * With [bottomReach] zero, and in the embedded pane (INV-RT-7), none of this exists: no node, no modifier.
 * [luminousProgressSource], when the shell gives one, IS the shell's reach tween, so `luminousProgress` and the reach end on the same frame.
 */
@Composable
fun NowPlayingScreen(
    viewModel: PlaybackViewModel,
    modifier: Modifier = Modifier,
    onNavigateToAlbum: (Long) -> Unit = {},
    onNavigateToArtist: (String) -> Unit = {},
    onAddCurrentSongToPlaylist: (Song) -> Unit = {},
    embedded: Boolean = false,
    verse: VerseFeed? = null,
    bottomReach: androidx.compose.ui.unit.Dp = 0.dp,
    luminousProgressSource: androidx.compose.runtime.State<Float>? = null,
) {
    // All state observed from engine truth via lifecycle-aware collection.
    // collectAsStateWithLifecycle stops collection when activity is stopped (§I.6).
    val staticDiag by viewModel.staticDiagnostics.collectAsStateWithLifecycle()
    // Merged pipeline diagnostics for pipeline-type branching.
    // Routes to HereticalDiagnostics when HERETICAL; PlaybackDiagnostics otherwise.
    val pipelineDiag by viewModel.pipelineDiagnosticsFlow.collectAsStateWithLifecycle()
    val positionFrames by viewModel.positionFrames.collectAsStateWithLifecycle()
    val targetFrames by viewModel.targetFrames.collectAsStateWithLifecycle()
    val positionMs by viewModel.positionMs.collectAsStateWithLifecycle()
    val playerVisualizer by viewModel.playerVisualizer.collectAsStateWithLifecycle()   // The Display toggle
    val durationMs by viewModel.durationMs.collectAsStateWithLifecycle()
    val seekEnabled by viewModel.seekEnabled.collectAsStateWithLifecycle()
    val queueSnapshot by viewModel.queueSnapshot.collectAsStateWithLifecycle()
    val isSessionActive by viewModel.isSessionActive.collectAsStateWithLifecycle()
    val isPaused by viewModel.isPaused.collectAsStateWithLifecycle()
    val vowHeld by viewModel.vowHeld.collectAsStateWithLifecycle()
    // Typed tap→sound truth — drives the
    // starting glow (Kept Vow grammar) + skip-affordance dim on the transport.
    val isSessionStarting by viewModel.isSessionStarting.collectAsStateWithLifecycle()
    // Range-unsupported stream — seeks cannot be
    // served by re-positioning; used to hold the glow while a seek settles.
    val networkRangeUnsupported by viewModel.networkRangeUnsupported.collectAsStateWithLifecycle()
    // Typed mid-stream stall truth
    // — the producer is starved (network hiccup), position frozen. Fourth glow
    // driver on the transport (Kept Vow grammar).
    val isStreamStalled by viewModel.isStreamStalled.collectAsStateWithLifecycle()
    val errors by viewModel.errors.collectAsStateWithLifecycle()
    // Typed network reasons reach the existing DismissibleErrorBubble pipeline via
    // EngineError.summary (built from ProbeFailureReason.userVisibleCopy() at
    // QueueEventBridge.errorBuild sites). No engineError collection is needed here: the
    // existing `errors` collection above already carries typed-summary EngineErrors.
    // The serverDepartedEvent SharedFlow remains in PVM but goes unconsumed on this screen.
    // Track failure on the departed server surfaces its own bubble via the typed-reason
    // path; an additional transient would be redundant.
    val queueScopeLabel by viewModel.queueScopeLabel.collectAsStateWithLifecycle()
    val hasCoherenceGateZero by viewModel.hasCoherenceGateZero.collectAsStateWithLifecycle()
    val ambientStyle by viewModel.ambientStyle.collectAsStateWithLifecycle()
    val sleepTimerState by viewModel.sleepTimerState.collectAsStateWithLifecycle()
    // Whether the Share entry is live (no craft running, the player's card whole).
    val shareAvailable by viewModel.shareAvailable.collectAsStateWithLifecycle()
    val shareCrafting = viewModel.shareCraft.collectAsStateWithLifecycle().value !is com.voxmachinaaudio.player.share.ShareCraft.Idle
    // BP-streak for Kindled Cog color interpolation.
    val bpStreakCurrent by viewModel.bpStreakCurrent.collectAsStateWithLifecycle()
    // Auto-fires on Charta summon via triggerAssay() at the openOverlay(CHARTA) call site;
    // this screen only collects+renders. Null until sealed (ChartaReveal/AssayReveal gate
    // the loading→seal render on AssayResult.sealed, not merely non-null).
    val assayResult by viewModel.assayResult.collectAsStateWithLifecycle()

    // Write-through reconciler.
    // If a persisted MATERIAL ambient style (minSdk > device API) reaches this composition
    // on a sub-Tiramisu device (persisted from a higher-API device, or OS downgrade),
    // write BLUR back to DataStore so the picker and render surface stay in sync.
    // AmbientBackground.kt carries a symmetric same-frame defensive guard for the one
    // composition frame that may fire before this LaunchedEffect settles; that guard is
    // the durable reconciler. This write-through ensures the persisted value is corrected
    // so the state never re-emerges across process death.
    LaunchedEffect(ambientStyle) {
        if (ambientStyle.minSdk > android.os.Build.VERSION.SDK_INT &&
            ambientStyle != AmbientStyle.BLUR) {
            viewModel.setAmbientStyle(AmbientStyle.BLUR)
        }
    }

    // Staged display state — updates are sequenced AFTER scroll to prevent
    // edge-page flash. Content is derived from engine truth (queueSnapshot),
    // timing is controlled to ensure visual coherence.
    //
    // Synchronous snap: staged vars update immediately during composition when
    // the current track changes. This eliminates the one-frame lag that caused
    // stale album art / metadata to flash on queue replacement.
    // Pager recenter remains in LaunchedEffect (requires suspension).
    // Five-slot window (prev2/prev/current/next/next2) with the same staged-rebind discipline,
    // single source of truth: ProcessionLogic.deriveProcessionWindow.
    var displayedPrev2 by remember { mutableStateOf<TrackDisplay?>(null) }
    var displayedPrev by remember { mutableStateOf<TrackDisplay?>(null) }
    var displayedCurrent by remember { mutableStateOf<TrackDisplay?>(null) }
    var displayedNext by remember { mutableStateOf<TrackDisplay?>(null) }
    var displayedNext2 by remember { mutableStateOf<TrackDisplay?>(null) }

    // Center index 2 of 5 (prev2/prev/CURRENT/next/next2). beyondViewportPageCount = 2 is
    // pinned: the settle-await invisibility argument requires pages 0/4 composed at recenter
    // time, and ±2 art must be prewarmed. Cost: up to 5 art compositions × dual live instance.
    val pagerState = rememberPagerState(initialPage = PROCESSION_CENTER_PAGE) { 5 }
    // Hoisted from inline-at-pager-call-site to screen-top for extraction hygiene
    // (single declaration site, single consumer below). PagerDefaults.flingBehavior
    // is @Composable and internally `remember`s on (state, specs, density,
    // layoutDirection) — the returned FlingBehavior is stable across recompositions
    // without an outer remember wrap.
    //
    // Consumed by HorizontalPager below for finger-swipe-release physics. The button
    // handlers (onSkipNext/onSkipPrevious) deliberately do NOT use this — they use
    // a tween for crisp, tail-free dispatch. The two
    // gesture paths intentionally diverge: swipe = continuous physical metaphor
    // (spring/momentum), button = discrete confirmation intent (tween/deterministic).
    // Do not "unify" the two registers:
    // unification reintroduces the spring-tail dead-time that delayed dispatch.
    val pagerFlingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        snapAnimationSpec = spring(
            dampingRatio = 0.75f,
            stiffness = Spring.StiffnessMediumLow,
        ),
    )
    val coroutineScope = rememberCoroutineScope()
    // Pipeline card visibility — toggled by sustained press-and-hold on metadata
    var showPipeline by remember { mutableStateOf(false) }
    val pipelineView = LocalView.current  // For haptic feedback on pipeline peek trigger

    // Auto-dismiss the latched Pipeline
    // Card on DAC detach. When clearDeviceCapabilities() fires (EngineDiagnostics-
    // Publisher.kt:151, called from UsbConnectionManager on physical USB detach),
    // staticDiag.device transitions to null. A latched card showing a now-empty
    // pipeline (no device, no session) is a quiet lie — close it instead.
    // Closing also avoids a triple-null shell collapse on concurrent DAC-detach + track-transition.
    LaunchedEffect(staticDiag.device) {
        if (showPipeline && staticDiag.device == null) {
            showPipeline = false
        }
    }

    // Queue browse mode
    var queueBrowseMode by remember { mutableStateOf(false) }
    val queueTransition by animateFloatAsState(
        targetValue = if (queueBrowseMode) 1f else 0f,
        animationSpec = tween(450, easing = EaseInOutCubic),
        label = "queueTransition",
    )

    // Cantor Obscura state.
    // Ephemeral state — not rememberSaveable; resets on config change.
    // FORCER mutual-exclusion: showingObscura, queueBrowseMode, showPipeline are mutually
    // exclusive. Entering one clears the others (see gate sites below).
    //
    // All Cantor state vars are co-located here: a single authoritative declaration site.
    //
    // Write-ordering invariant:
    // cantorMode MUST be written BEFORE showingObscura = true at every entry point. Reverse
    // ordering causes one recomposition frame to render the panel with the prior mode's content.
    var showingObscura by remember { mutableStateOf(false) }
    var obscuraAlbumTracks by remember { mutableStateOf<List<Song>>(emptyList()) }
    var obscuraAlbumName by remember { mutableStateOf("") }
    // Cantor mode-state plumbing. Always ALBUM; artist-name
    // tap entry point will write ARTIST. cantorMode is declared here, adjacent to the
    // three Cantor Obscura state vars.
    var cantorMode by remember { mutableStateOf(CantorMode.ALBUM) }
    // obscuraTargetAlbumId: re-scroll-to-playing anchor in ALBUM mode + auto-dismiss discriminator
    // (Phase 4 combined flow). Initialized to 0L (sentinel = no valid album). Phase 3 populates
    // this on every art-tap open and on every mode-swap re-open commit.
    var obscuraTargetAlbumId by remember { mutableStateOf(0L) }
    // obscuraAnchorTrackId: the playing track-id captured at the moment the ALBUM Cantor was
    // last anchored. Distinguishes a genuine
    // track advance (id changes → dismiss) from a mid-flight album re-split (id unchanged,
    // albumId moves → re-anchor). Written in lockstep with obscuraTargetAlbumId at every
    // ALBUM-mode anchor site. Null when no ALBUM anchor is active.
    var obscuraAnchorTrackId by remember { mutableStateOf<Long?>(null) }
    // obscuraArtistName: panel header text in ARTIST mode + auto-dismiss discriminator.
    // Null when no artist context is active (i.e., when in ALBUM mode). Populated on
    // artist-name tap and on mode-swap re-open commit.
    var obscuraArtistName by remember { mutableStateOf<String?>(null) }
    // obscuraArtistAlbums: ObscuraAlbumRow list source in ARTIST mode (Phase 3). Empty in Phase 1.
    var obscuraArtistAlbums by remember { mutableStateOf<List<AlbumSummary>>(emptyList()) }

    // chartaOpen: the Charta reveal's own overlay flag,
    // joining the exclusivity quartet that openOverlay()/activeOverlay()/dismissActiveOverlay()
    // already carry a CHARTA branch for (in lockstep). Direct writes forbidden outside
    // openOverlay()/the Charta's own dismiss path, mirroring the other three flags.
    var chartaOpen by remember { mutableStateOf(false) }

    // dismissCantor() — canonical dismiss path for every Cantor Obscura close.
    // ALL dismiss callers (X-button, BackHandler, album-change auto-dismiss, track-tap
    // implicit close, album-navigate close) MUST route through this function.
    // Direct writes of `showingObscura = false` are forbidden outside this body.
    // The dismiss path is just the visibility flip; mode swaps commit content directly, with no dissolve-and-re-open.
    fun dismissCantor() {
        showingObscura = false
    }

    // openOverlay(target) — canonical open path for every overlay surface on this screen.
    // Write-side twin of
    // dismissCantor() above: this is the SOLE writer of the overlay-flag quartet
    // (showingObscura, queueBrowseMode, showPipeline, chartaOpen).
    // Direct writes of these flags to `true` are forbidden outside this body.
    // Clearing to `false` on dismiss remains the province of each surface's own dismiss
    // path (dismissCantor(), the queue-exit sites, the pipeline dismiss sites) — this
    // function only ever OPENS, and always clears every sibling flag first so exclusivity
    // holds by construction regardless of which flags were previously set.
    //
    // This is an in-file idiom, not a reducer: it consolidates overlay-flag WRITES, not
    // state ownership or read-side control flow. Cantor's mode-specific payload fields
    // (cantorMode, obscuraAlbumTracks, etc.) and the Pipeline Card's own data remain each
    // call site's responsibility — openOverlay only settles the mutual-exclusion flags.
    fun openOverlay(target: Overlay) {
        showingObscura = false
        queueBrowseMode = false
        showPipeline = false
        chartaOpen = false
        when (target) {
            Overlay.QUEUE -> queueBrowseMode = true
            Overlay.CANTOR -> showingObscura = true
            Overlay.PIPELINE -> showPipeline = true
            Overlay.CHARTA -> {
                chartaOpen = true
                // Auto-fire on every summon: cache-hit no-op on re-summon of the same track inside
                // triggerAssay() itself, so this unconditional call on every CHARTA open is deliberate
                // and cheap.
                viewModel.triggerAssay()
            }
            Overlay.NONE -> Unit
        }
    }

    // activeOverlay — read-side derivation consulted by inline guards at each surface's own
    // gesture/visibility site. Documented precedence (highest first): QUEUE > CANTOR >
    // PIPELINE > CHARTA > NONE. This is NOT a when-dispatch that centralizes control flow —
    // each surface still owns its own guard/visibility expression; this value exists so those
    // guards consult one shared derivation instead of re-deriving overlay identity ad hoc.
    // (Chosen precedence mirrors the current FORCER ordering: openOverlay always clears the
    // other flags, so in practice at most one is ever true — precedence here is a defensive
    // tie-break, not a live contention resolver.)
    val activeOverlay = when {
        queueBrowseMode -> Overlay.QUEUE
        showingObscura -> Overlay.CANTOR
        showPipeline -> Overlay.PIPELINE
        chartaOpen -> Overlay.CHARTA
        else -> Overlay.NONE
    }

    // dismissActiveOverlay() — unified dismiss path for the system-back gesture.
    // Routes through each surface's own canonical dismiss (dismissCantor() for CANTOR;
    // direct flag-clear for QUEUE/PIPELINE, mirroring their existing dismiss sites — the
    // vertical-drag queue-exit branch in detectVerticalDragGestures and the pipeline
    // tap-outside dismiss. Those sites carry
    // NO side effect beyond the flag write, so this raw clear is behaviorally equivalent
    // to their dismissal.
    fun dismissActiveOverlay() {
        when (activeOverlay) {
            Overlay.QUEUE -> queueBrowseMode = false
            Overlay.CANTOR -> dismissCantor()
            Overlay.PIPELINE -> showPipeline = false
            Overlay.CHARTA -> chartaOpen = false
            Overlay.NONE -> Unit
        }
    }

    // System-back dismissal. NOTE: a nested
    // BackHandler lives one layer down in QueueRail (enabled = editMode). By Compose LIFO
    // precedence QueueRail's handler composes deeper and wins first while the queue is open
    // in edit mode — first back exits edit mode, a second back falls to THIS handler and
    // dismisses the queue (two-press behavior).
    // Enabled only when an overlay is active; inert (falls through to default back) when NONE.
    // This is the screen's ONLY back handler. In LUMINOUS with no overlay open, Back falls
    // to the shell's close and the level is kept (canon Amendment VIII). No overlay can open in
    // LUMINOUS (the vertical gestures are off and every pager tap target sits behind the stage); one already open is
    // dismissed by the entry chevron's own tap, so no standing effect watches for one.
    BackHandler(enabled = activeOverlay != Overlay.NONE) {
        dismissActiveOverlay()
    }

    // Collect allSongs snapshot for albumLookup and Song→OneFilePlaybackRequest conversion.
    val allSongsSnapshot by viewModel.allSongsUnfiltered.collectAsStateWithLifecycle()

    // currentPlayingAlbumAndArtist — combined discriminator for the Cantor Obscura
    // polymorphic auto-dismiss. Drives same-album-stays (ALBUM mode) and same-artist-stays
    // (ARTIST mode) auto-dismiss. Route through dismissCantor() — NOT a direct
    // showingObscura = false write.
    val current by viewModel.currentPlayingAlbumAndArtist.collectAsStateWithLifecycle()
    // Playing track-id, the discriminator that separates a GENUINE track advance from a
    // mid-flight album re-split. On a
    // background `syncFilesystem`→`recomputeAlbumIdentities` sweep, a retagged-edition
    // cohort can SPLIT its `albumId` while the playing track's id is UNCHANGED. That
    // reshapes `current.albumId` without any track advance. We must NOT treat that as a
    // navigation-away (which would `dismissCantor()` under the listener's thumb): a
    // re-split RE-ANCHORS the ALBUM Cantor to the playing track's new album instead.
    val currentPlayingTrackId = queueSnapshot?.currentTrack?.id
    LaunchedEffect(current) {
        if (!showingObscura) return@LaunchedEffect
        val (currentAlbumId, currentArtist) = current
        when (cantorMode) {
            CantorMode.ALBUM -> {
                when (
                    decideCantorAlbumReanchor(
                        currentAlbumId = currentAlbumId,
                        anchorAlbumId = obscuraTargetAlbumId,
                        currentPlayingTrackId = currentPlayingTrackId,
                        anchorTrackId = obscuraAnchorTrackId,
                    )
                ) {
                    CantorAlbumReanchorDecision.STAY -> Unit
                    CantorAlbumReanchorDecision.REANCHOR -> {
                        // Re-anchor: sibling-write the album fields together (mirror the
                        // onModeSwap ALBUM branch idiom below) so the panel never renders a
                        // stale id/track-list pairing. albumLookup falls back to the prior
                        // list only on a transient empty read (data inconsistency).
                        val resolved = allSongsSnapshot.firstOrNull { it.id == currentPlayingTrackId }
                        if (resolved != null && currentAlbumId != null) {
                            obscuraAlbumName = resolved.album
                            obscuraAlbumTracks = albumLookup(resolved, allSongsSnapshot) ?: obscuraAlbumTracks
                            obscuraTargetAlbumId = currentAlbumId
                            obscuraAnchorTrackId = currentPlayingTrackId
                        } else {
                            // Could not resolve the track in the fresh snapshot — degrade to
                            // dismiss rather than hold a stale anchor (graceful, I6).
                            dismissCantor()
                        }
                    }
                    CantorAlbumReanchorDecision.DISMISS ->
                        dismissCantor()  // genuine advance — NOT showingObscura = false directly
                }
            }
            CantorMode.ARTIST -> {
                if (!matchesArtist(currentArtist ?: "", obscuraArtistName ?: "")) {
                    dismissCantor()  // NOT showingObscura = false directly
                }
            }
        }
    }

    // The Pressing Sheet's own track-change auto-dismiss,
    // co-located with the Cantor's twin above. The Charta is a per-track document, not a
    // live HUD: when the now-playing track's identity changes (natural advance OR user
    // skip) while the Charta is open, dismiss it — a bound assay would otherwise sit
    // torn-down-but-not-rebuilt (observeAssayTrackChange already cancels the old track's
    // assay; nothing re-fires triggerAssay(), which is bound to the summon edge, not a
    // follow model — deliberately). This effect is a PURE UI-state flip.
    // No assay-machinery is touched here.
    //
    // Any change of currentPlayingTrackId while chartaOpen dismisses; a same-id
    // seek does not (the key is identity, not position).
    // Idempotent / safe. chartaOpen starts false and only becomes true via a user
    // summon (which does not change the track id), so the initial run — and any run while
    // already closed — is a harmless no-op; the `shouldDismissCharta` guard alone suffices,
    // no additional "has seen a track yet" flag is needed.
    // Decision extracted to the pure `shouldDismissCharta` predicate
    // ("open AND id changed"), unit-tested in
    // ChartaDismissGuardTest, mirroring prunedChartaProvenance and the Cantor's
    // decideCantorAlbumReanchor.
    // The discriminator is trackKey (uriString), not the
    // numeric id: every network track carries the sentinel id 0L, so an id-keyed effect
    // could not see a network→network advance. Equivalent for library tracks (distinct
    // id ⇔ distinct uri); same-track seeks leave the key unchanged.
    val currentChartaTrackKey = queueSnapshot?.currentTrack?.trackKey
    var previousChartaTrackKey by remember { mutableStateOf(currentChartaTrackKey) }
    LaunchedEffect(currentChartaTrackKey) {
        if (shouldDismissCharta(currentChartaTrackKey, previousChartaTrackKey, chartaOpen)) {
            chartaOpen = false
        }
        previousChartaTrackKey = currentChartaTrackKey
    }

    // ARTIST reactive refresh. A
    // mid-flight re-split reshapes the artist's discography (one album row becomes two).
    // The ARTIST Cantor holds `obscuraArtistAlbums`, a snapshot taken at open / mode-swap;
    // without this effect it would render stale album rows (wrong trackCount, missing the
    // new edition) until dismiss. Guarded to fire only while the ARTIST Cantor is showing,
    // and only re-derives (never dismisses) — the artist identity is unchanged by a re-split
    // (only album identity widens), so the ARTIST auto-dismiss discriminant above stays put.
    LaunchedEffect(allSongsSnapshot) {
        if (!showingObscura || cantorMode != CantorMode.ARTIST) return@LaunchedEffect
        val trackId = currentPlayingTrackId ?: return@LaunchedEffect
        val resolved = allSongsSnapshot.firstOrNull { it.id == trackId } ?: return@LaunchedEffect
        obscuraArtistAlbums = artistLookup(resolved, allSongsSnapshot)
    }


    // Immersive Collapse
    val isCollapsed by viewModel.isPlayerCollapsed.collectAsStateWithLifecycle()
    // The three-level state behind `isCollapsed` (= level >= COLLAPSED).
    val playerLevel by viewModel.playerLevel.collectAsStateWithLifecycle()
    // The LUMINOUS mode's own background slot (L13, F5): displayed in LUMINOUS only; never the reconciler's input.
    val luminousAmbientStyle by viewModel.luminousAmbientStyle.collectAsStateWithLifecycle()
    // The LUMINOUS stage's renderer, the mode's own remembered pick: never the ambient style.
    val luminousVariant by viewModel.luminousVariant.collectAsStateWithLifecycle()
    // `isCollapsed`
    // is SHARED `PlaybackViewModel` state — one flow, read by BOTH the standalone
    // and embedded NowPlayingScreen instances (dual-live-instance
    // design). The level writers are all events: NORMAL/COLLAPSED are written by the
    // header chevron, the tablet-corner chevron and the inverted entry chevron (Back writes no level);
    // LUMINOUS by the entry chevron alone. The chevrons are suppressed in embedded (and no writer runs from it) — but
    // suppressing the WRITE doesn't insulate embedded from the shared READ.
    // Counterexample (reachable): user collapses the STANDALONE
    // player (bottom-bar Now Playing tab, always present) -> navigates to the
    // Library two-pane -> the embedded pane's transport-zone Box (~:3256) renders
    // at alpha 0, pointer-consuming, semantics-disabled — invisible, non-
    // interactive, and with NO in-pane recovery (no chevron there to un-collapse
    // it). Rule: the embedded pane never renders collapse state —
    // collapse is standalone-presentation only; a pane with no collapse
    // affordance must not observe one. `embeddedAwareCollapsed` is the derive-
    // not-mutate gate: every collapse-driven VISUAL/interaction effect downstream
    // branches on it, so embedded always renders expanded regardless of the
    // shared flag's state. The raw `isCollapsed` write path is untouched — this
    // file must NEVER write `setPlayerLevel(...)` from composition, which
    // would stomp the user's deliberate standalone collapse the moment the
    // embedded pane happens to recompose.
    val embeddedAwareCollapsed = !embedded && isCollapsed
    val transportAlpha by animateFloatAsState(
        targetValue = if (embeddedAwareCollapsed) 0f else 1f,
        animationSpec = tween(300, easing = EaseInOutCubic),
        label = "transportAlpha",
    )
    // `luminous` is the embedded-aware derive that gates EVERY LUMINOUS effect
    // (the same posture as `embeddedAwareCollapsed`): the embedded pane never shows the level and never writes it.
    // Composition never writes the level. Its writers are events only: NORMAL/COLLAPSED by the header chevron, the
    // tablet-corner chevron (both `stepChevron`) and the inverted entry chevron; LUMINOUS by the entry chevron alone.
    // Back writes no level: in LUMINOUS it closes the player and the level is kept. The
    // stage's taps write only the controls' state, never the level.
    val luminous = !embedded && playerLevel == PlayerLevel.LUMINOUS
    // The chrome's 300 ms fade (header, art pager, fidelity readout) and the stage's arrival; 0 outside LUMINOUS.
    // With a [luminousProgressSource] (the shell's reach tween, which is the standalone screen's) the screen reads that
    // very State, so its descent and the shell's reach end on the same frame; alone (the embedded pane, a harness) it owns the tween.
    val luminousProgress by (luminousProgressSource ?: animateFloatAsState(
        targetValue = if (luminous) 1f else 0f,
        animationSpec = tween(300, easing = EaseInOutCubic),
        label = "luminousProgress",
    ))
    // The footprint the host reached over (0 in the embedded pane, outside LUMINOUS, and from the first frame of
    // a player close, where the level stays LUMINOUS), and the share of it
    // that lies ABOVE the system navigation inset: the controls descend by that, times `luminousProgress`. The inset is
    // READ, never consumed (NowPlayingBudget: no second `windowInsetsPadding` in this file); not read at all at rest.
    val reachDp = if (embedded) 0.dp else bottomReach
    val navInsetPx = if (reachDp > 0.dp) WindowInsets.navigationBars.getBottom(LocalDensity.current) else 0
    // The ONE descent. The seekbar, the transport wrapper and the floating chevron all place by this lambda (read
    // in the placement phase only; nothing recomposes per frame): 0 at the first frame in, the full footprint above the
    // inset at LUMINOUS, 0 again at the last frame of a chevron exit. On a player close the reach drops on the first
    // frame, so the descent is 0 from then. Always 0 when there is no reach.
    val descendPx = ((with(LocalDensity.current) { reachDp.roundToPx() }) - navInsetPx).coerceAtLeast(0)
    val descentNowPx: () -> Int = { (descendPx * luminousProgress).roundToInt() }
    // The chevron's host. It lives at the BoxWithConstraints level (whose bounds reach the screen's bottom), not in
    // the weighted pager container, whose bounds end above the descended chevron. These record the container's root top
    // and height and the host's root top (written from placement callbacks, read only in the layout phase).
    var chevronContainerRootTopPx by remember { mutableIntStateOf(0) }
    var chevronContainerHeightPx by remember { mutableIntStateOf(0) }
    var chevronHostRootTopPx by remember { mutableIntStateOf(0) }
    // The chevron's below-the-seekbar anchor reads two MEASURED roots, each published at REST (the descent it carried when
    // measured taken out): the seekbar's top, and the transport row's top (the wrapper's first spacer's bottom: the transport wrapper's drop
    // included, never rebuilt by hand). The chevron's lambdas add the descent they have THIS frame back, in the placement phase,
    // so the anchor is exact on every frame of the glide (a figure written from a positioned callback alone trails by one frame).
    // 0 until measured.
    var seekbarRestTopPx by remember { mutableIntStateOf(0) }
    var transportRowRestTopPx by remember { mutableIntStateOf(0) }
    // The verse host's top in root pixels at REST (the wrapper's descent it carried when measured taken out;
    // `transportDescentNowPx()` is added back at read, in the layout phase, so it is exact on every frame of the glide).
    // `NO_VERSE_HOST` while no host is composed. The lower stage zone ends above the host whenever it is composed.
    var verseHostRestTopPx by remember { mutableIntStateOf(NO_VERSE_HOST) }
    // True only while the fade or LUMINOUS is live. The fade layers and the stage exist ONLY then (laws_compendium
    // ui.U2, the Adreno RenderNode class; INV-RT-7): NORMAL, COLLAPSED and the embedded pane carry exactly the nodes
    // they did before the stage existed, except that, with the Display toggle on (the Player Visualizer), NORMAL and COLLAPSED also carry the
    // band, the content host's first child, never the embedded pane. Derived, so the 300 ms of progress does
    // not recompose this scope.
    val luminousFading by remember { derivedStateOf { luminousProgress > 0f } }
    // The shared light of the stage: the effect stack's state, read by the stage and by the lit background. It
    // exists only while the fade or LUMINOUS is live, so each stay begins from a flat, quiet picture; NORMAL, COLLAPSED
    // and the embedded pane carry nothing of it (the Player Visualizer's band, when its toggle is on, owns a light of its own).
    val luminousLight = if (!embedded && luminousFading) remember { LuminousLight() } else null
    val luminousSignals = remember { LuminousStageSignals() }
    // The stage owns its renderers (the metal and the trails): they are made when the stage is composed and freed
    // when it leaves, so NORMAL and COLLAPSED hold none of it (the band holds a ring of its own, no metal).
    // The mode's displayed background and its pick handler, computed once for both pickers and the background:
    // in LUMINOUS the slot, never `setAmbientStyle`; the reconciler above keeps reading the user's own style.
    val displayedAmbientStyle = if (luminous) luminousAmbientStyle else ambientStyle
    val onAmbientStylePicked: (AmbientStyle) -> Unit = {
        if (luminous) viewModel.setLuminousAmbientStyle(it) else viewModel.setAmbientStyle(it)
    }
    // The summoned controls' ONE state holder: visibility is `luminous && up`;
    // holds (paused, picker open, scrubbing) only suspend the 4 s timer. Picker and scrub arrive as events.
    val playingNow = isSessionActive && !isPaused
    val controls = rememberLuminousControlsState(luminous = luminous, playing = playingNow)
    // The controls' 300 ms fade and its touch gate (see where the transport reads them). Hoisted here so the floating chevron follows the SAME
    // two values in LUMINOUS (it fades with the summoned controls and takes no touch while they are hidden or fading); never a second copy.
    val controlsVisible = luminous && controls.up
    val controlsAlpha by animateFloatAsState(
        targetValue = if (controlsVisible) 1f else 0f,
        animationSpec = tween(300, easing = EaseInOutCubic),
        label = "luminousControlsAlpha",
    )
    val controlsTouchLive by remember(controlsVisible) { derivedStateOf { controlsVisible && controlsAlpha >= 0.5f } }
    // The floating chevron's ONE alpha, a cross-fade between its two homes by `luminousProgress`: the rest-state
    // fade (`1 - transportAlpha`: shown in COLLAPSED) and, in LUMINOUS, the summoned controls' own (`controlsAlpha`). It
    // is read in the graphics layer; its touch gate is derived from the SAME value (live at half or more of its drawn alpha), so
    // the chevron is never visible and dead, nor invisible and live. Unlike `controlsTouchLive` it does not drop the instant the
    // controls start to hide: it stays live until it has faded to half.
    val chevronAlpha: () -> Float = { lerp(1f - transportAlpha, controlsAlpha, luminousProgress) }
    val chevronTouchLive by remember { derivedStateOf { chevronAlpha() >= 0.5f } }
    // The exit window (mirroring the entry's rule): on the way OUT of LUMINOUS by the chevron (`!luminous && luminousFading`;
    // a player close keeps the level, so `luminous` stays true and this window never opens) the elements
    // that were hidden with the controls fade back in, and a touch on one is live only once its drawn alpha reaches half, so a tap
    // never acts unseen. Derived per frame from `luminousProgress` and `controlsAlpha` (never latched), they read true outside
    // the fade, where nothing is attached. The header chevron and the pager draw at `1 - progress`; the seekbar at
    // `min(1, controlsAlpha + 1 - progress)`.
    val pagerExitLive by remember { derivedStateOf { luminousProgress <= 0.5f } }
    val seekbarExitLive by remember { derivedStateOf { minOf(1f, controlsAlpha + 1f - luminousProgress) >= 0.5f } }
    // Auto-dismiss queue mode when session ends or queue shrinks below 2
    LaunchedEffect(isSessionActive) {
        if (!isSessionActive) queueBrowseMode = false
    }
    val queueSize = queueSnapshot?.queueSize ?: 0
    LaunchedEffect(queueSize) {
        if (queueSize <= 1 && queueBrowseMode) queueBrowseMode = false
    }
    val canEnterQueueMode = isSessionActive && !queueBrowseMode && queueSize > 1

    // Closing Vigil — sleep timer dialog toggle.
    var showSleepTimerDialog by remember { mutableStateOf(false) }

    // Manual skip gate: while a button-driven skip is in flight (pager animating
    // to edge → settle → engine processes → pager recenters), defer staged triple
    // rebinding until the pager is back at center. Prevents the "flash of next-next"
    // where page 2 briefly renders track n+2 because the staged triple updated
    // before the pager recentered.
    var manualSkipInFlight by remember { mutableStateOf(false) }
    // Exactly-once dispatch guard for the settle-driven LaunchedEffect below.
    // Rapid taps
    // can cause animateScrollToPage cancellations to flip `isScrollInProgress`
    // false transiently mid-animation; without this guard, each transient flip
    // re-fires the dispatch effect, producing more skip dispatches than user
    // taps. The flag is set at dispatch site and cleared when the pager returns
    // to center (engine commit → recenter), so one user gesture = one skip
    // dispatch regardless of how many transient `isScrollInProgress` flips the
    // animation cancellation produces.
    var skipDispatchedThisCycle by remember { mutableStateOf(false) }
    LaunchedEffect(pagerState.currentPage) {
        if (pagerState.currentPage == PROCESSION_CENTER_PAGE) skipDispatchedThisCycle = false
        // `manualSkipInFlight` is NOT cleared here. An
        // unconditioned center-page clear is corrupted by a decoupled return:
        // the user can drag the pager back to center while a dispatched skip is
        // still unconfirmed, wiping the latch BEFORE the eventual rebind reads
        // it into `advanceWasManual`.
        // The RepeatMode.ONE no-op leak is instead cleared in the
        // recenter effect below, conditioned on no-rebind-pending.
    }
    // The pager's own button-skip dispatch, hoisted from TransportControls' two inline lambdas so the LUMINOUS
    // controls reuse it: there is ONE skip path, the pager's. It tween-animates
    // the pager to the skip arm with a deterministic duration (no spring tail), so the settle-driven
    // dispatch below fires at a crisp moment. Page 3 is the "next" arm, page 1 the "previous" arm
    // (center is 2). Same dispatch path as the swipe handler; only the scroll physics differ.
    fun skipNextViaPager() {
        if (isSessionActive) {
            manualSkipInFlight = true
            coroutineScope.launch {
                pagerState.animateScrollToPage(
                    page = 3,
                    animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                )
            }
        }
    }
    fun skipPreviousViaPager() {
        if (isSessionActive) {
            manualSkipInFlight = true
            coroutineScope.launch {
                pagerState.animateScrollToPage(
                    page = 1,
                    animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                )
            }
        }
    }
    // Five-slot derivation, SINGLE SOURCE: `deriveProcessionWindow` reads ONLY
    // `queueSnapshot.displayOrder` + `currentDisplayIndex` + `repeatMode` — all
    // THREE fields of the SAME snapshot — NEVER `previousTrack`/`nextTrack`
    // (the legacy two-source read that could disagree with a hard-bounds
    // `displayOrder[idx±1]` at a queue edge under RepeatMode.ALL/ONE — that
    // disagreement was the wrap/freeze FEATURE, not source corruption; see
    // ProcessionLogic.deriveProcessionWindow's KDoc for the full legacy-mirror
    // citation). The rebind key is the true 5-tuple of entry IDs
    // (`ProcessionWindow.rebindKey`) — ANY queue mutation OR repeat-mode
    // toggle touching any of the five slots changes it (the rebind-key completeness proof is in
    // the same KDoc).
    val displayOrder = queueSnapshot?.displayOrder ?: emptyList()
    val currentDisplayIndex = queueSnapshot?.currentDisplayIndex ?: -1
    val queueRepeatMode = queueSnapshot?.repeatMode ?: RepeatMode.OFF
    // The settle effect
    // is keyed on isScrollInProgress, so its closure freezes composition-time
    // values — a repeat-mode toggle landing between settle and coroutine
    // execution would let the ONE arm below misclassify a content-changing OFF
    // skip as a ONE no-op. rememberUpdatedState always yields the latest
    // composition's value at execution time, closing the race by construction
    // (same idiom as currentSpeedMultiplier below).
    val liveRepeatMode by androidx.compose.runtime.rememberUpdatedState(queueRepeatMode)
    // Retained (not derivation input — TransportControls' key/read below);
    // `deriveProcessionWindow` above never reads
    // this, only `displayOrder`/`currentDisplayIndex`/`repeatMode`.
    //
    // All network tracks share id=0L,
    // so network→network transitions would be invisible to id-keyed consumers. trackKey
    // (= uriString) is unique for every distinct track. (The procession rebind key is
    // unaffected — it keys on entryId, which is already collision-free.)
    val currentTrackKey = queueSnapshot?.currentTrack?.trackKey
    val processionWindow = remember(displayOrder, currentDisplayIndex, queueRepeatMode) {
        deriveProcessionWindow(displayOrder, currentDisplayIndex, queueRepeatMode)
    }
    val stagedTrackKey = remember {
        mutableStateOf<List<Long?>>(listOf(null, null, null, null, null))
    }
    // The settle effect below reads the derived rebind
    // key at execution time (same idiom as liveRepeatMode above); `stagedTrackKey.value`
    // is already live State.
    val liveRebindKey by androidx.compose.runtime.rememberUpdatedState(processionWindow.rebindKey)
    // Latched
    // manual-vs-natural discriminator for RackFocusArt below. Captured HERE, inside
    // the rebind block and BEFORE the `manualSkipInFlight = false` clear two lines
    // down — a live read anywhere else races the clear (by commit time
    // manualSkipInFlight is already false for BOTH manual and natural advances,
    // since this same block clears it unconditionally). Atomic with the
    // stagedTrackKey/displayedCurrent commit: same `if` body, same recomposition.
    var advanceWasManual by remember { mutableStateOf(false) }
    val shouldRebind = !manualSkipInFlight || pagerState.currentPage == PROCESSION_CENTER_PAGE
    if (shouldRebind && stagedTrackKey.value != processionWindow.rebindKey) {
        advanceWasManual = manualSkipInFlight  // latch BEFORE the clear below
        stagedTrackKey.value = processionWindow.rebindKey
        displayedPrev2   = processionWindow.slots[0]?.request.toDisplay()
        displayedPrev    = processionWindow.slots[1]?.request.toDisplay()
        displayedCurrent = processionWindow.slots[2]?.request.toDisplay()
        displayedNext    = processionWindow.slots[3]?.request.toDisplay()
        displayedNext2   = processionWindow.slots[4]?.request.toDisplay()
        manualSkipInFlight = false  // Rebind complete — skip is done
    }

    // The production verse feed, built here
    // because the seek-display record (below) is screen-local. A harness `verse` wins; the
    // embedded pane gets none, so no lyric read can run there (INV-RT-7). Keyed on the DISPLAYED
    // track (displayedCurrent, the staged rebind the art and title obey), never on the engine's
    // snapshot, which can lead it during a manual-skip settle.
    //
    // The seek-display record is the SCREEN's: remembered here, beside the feed,
    // handed to the feed as its read-only face and to the slider below as its own. `queuePresent` bounds the
    // feed's hold through a null displayed track and means a queue WITH TRACKS: the Heretical lane
    // publishes a NON-null snapshot with no current track and `queueSize` 0 when the queue is emptied
    // (PlaybackService.currentSharedQueueSnapshot), so a null snapshot and an emptied one are both "no track",
    // while a blink with tracks still queued is still held; `queueSize` is the screen's own count, declared
    // above. `currentTrackKey` (the ENGINE's track, declared above) lets the feed freeze its position while
    // the engine leads the pager. The feed is still keyed on the displayed track alone.
    val seekDisplay = remember { SeekDisplayState() }
    val queuePresent = queueSize > 0
    val ownVerseFeed = if (verse == null && !embedded) {
        val displayedVerseTrack = remember {
            derivedStateOf { displayedCurrent?.let { VerseTrackRef(it.trackKey, it.id) } }
        }
        rememberNowPlayingVerseFeed(
            viewModel = viewModel,
            displayedTrack = displayedVerseTrack,
            hasQueue = { queuePresent },
            engineTrackKey = { currentTrackKey },
            collapsed = embeddedAwareCollapsed,
            engineMs = { positionMs },
            durationMs = { durationMs },
            seekDisplay = seekDisplay,
        )
    } else {
        null
    }
    val verseFeed: VerseFeed? = if (embedded) null else (verse ?: ownVerseFeed)

    // Pager recenter — runs after composition when pager is at an edge.
    // UI observes engine result. Pager recenters instantly (no animated
    // return — the return slide was the "double animation").
    // Keyed on the five-tuple rebind key: mirrors the rebind block above so any
    // neighbor mutation that refreshes any of the five slots also re-evaluates
    // edge-recenter. The if-guard makes recompose-without-edge a no-op; widening
    // cannot cause a scroll cycle.
    // ALSO keyed on the snapshot's
    // currentGeneration — Law S2 bumps it unconditionally on EVERY skip
    // dispatch, BEFORE QueueManager.advance() runs, so it changes even when the
    // skip is a RepeatMode.ONE no-op and the rebind key structurally cannot
    // change (the stranding class: content-diff keys never fire on a
    // content-identical round-trip). Every engine terminal publishes a snapshot
    // carrying the bumped generation (cold-start, commitImmediateCut, voided
    // cut). Spurious firings (Law Q6 per-loop
    // bump under ONE, Stop/JumpTo/RemoveTrack) are no-ops via the center guard
    // below. Shape-only mutations (Append/Insert/Move) do not bump generation
    // and remain covered by the rebind key, as before.
    // SCOPE: this generation cure reaches
    // only the USB engine-coordinator path. Under HERETICAL the snapshot is
    // synthesized with a revision that rises only when the entries or the current
    // index change (PlaybackService.currentSharedQueueSnapshot), so a no-op skip
    // leaves it unchanged — this key CANNOT fire for it there. The heretical-path cure
    // for the ONE no-op skip is the direct dispatch-site recenter in the settle
    // effect below.
    LaunchedEffect(processionWindow.rebindKey, queueSnapshot?.currentGeneration) {
        // Clear the
        // manual-skip latch ONLY when no rebind is pending (staged quintuple ==
        // derived quintuple). TRUE on the RepeatMode.ONE no-op round-trip — the
        // generation bumped but content didn't, no rebind will ever run, this is
        // the sole clear for that cycle. FALSE on every content-changing cycle —
        // the pending rebind block latches `advanceWasManual` from this flag in
        // the composition phase and self-clears it; clearing here would lose
        // that race or be wiped early by a user drag back
        // to center mid-flight. Cleared BEFORE the scroll
        // so a user-grab cancelling scrollToPage cannot leak the latch. A
        // recenter refused by a drag is not retried by this effect (one shot
        // per key change, and the held dispatch latch stops the listener from
        // causing another): when a rebind is pending, the settle effect below
        // re-asserts it at the next rest (`SettleAction.Recenter`).
        // A content-identical cycle (no rebind pending)
        // keeps the old window and is not re-asserted.
        if (stagedTrackKey.value == processionWindow.rebindKey) {
            manualSkipInFlight = false
        }
        if (pagerState.currentPage != PROCESSION_CENTER_PAGE) {
            // Swipe/button-initiated: pager settled at edge. Instant snap to center.
            pagerState.scrollToPage(PROCESSION_CENTER_PAGE)
            // After recenter, the next composition will see pagerState.currentPage
            // == PROCESSION_CENTER_PAGE and shouldRebind becomes true — staged
            // quintuple updates with correct mapping.
        }
        // Engine-initiated (auto-advance): pager already at center. Rebind is immediate.
    }

    // User swipe handling — natural settle at edge, then dispatch intent.
    // UI expresses intent (skipNext/skipPrevious). Engine enforces feasibility.
    // No-DAC guard: without active session, pager scroll is disabled.
    //
    // Dispatch decision delegated to the pure `settleAction`
    // (ProcessionLogic.kt) — pages 1/3 are the renumbered skip arms (guards
    // preserved verbatim); pages 0/4 are the NEW explicit rubber-band arms
    // (a double-swipe during the settle-await window can
    // reach an outer page, which was geometrically impossible at 3 pages; a
    // `when` with no matching arm there would strand the pager off-center
    // indefinitely). Page 2 (center) is `SettleAction.None`.
    //
    // FOUR distinct stranding-hazard sequences exist at this
    // site (two double-swipe classes, a no-op-advance class,
    // and the refused recenter of a finger already dragging),
    // documented here since the drag and scroll-mutex
    // interaction below is machinery `ProcessionLogicTest` cannot reach (it
    // unit-tests the pure `settleAction` cells, the latch rows included):
    //
    //  (i) SKIP-IN-FLIGHT then over-swipe (self-heals, does NOT reach 0/4):
    //      user swipe #1 settles at page 1/3 -> `skipDispatchedThisCycle = true`,
    //      `manualSkipInFlight = true`, `viewModel.skipPrevious()/skipNext()`
    //      dispatched. A second swipe before the engine confirms re-fires this
    //      LaunchedEffect on the next `isScrollInProgress` transient flip, but
    //      the held latch (`skipInFlight` to `settleAction`) makes EVERY
    //      re-entry into this block dispatch nothing until the cycle clears —
    //      `settleAction` resolves `None` (or `Recenter`, sequence (iv), when a
    //      rebind is pending and the pager rests off centre), never a second
    //      dispatch, regardless of which
    //      page the pager visually reaches. Recovery: once the engine confirms,
    //      `processionWindow.rebindKey` changes (the five-slot derivation
    //      block above), which re-fires the recenter `LaunchedEffect` keyed on
    //      that same rebindKey -> `pagerState.scrollToPage(PROCESSION_CENTER_PAGE)`
    //      -> the next composition sees `currentPage == PROCESSION_CENTER_PAGE`,
    //      `skipDispatchedThisCycle` resets false (the effect keyed on
    //      `pagerState.currentPage` above), and the cycle is clean again. The
    //      pager may be VISUALLY at an outer page mid-sequence, but this
    //      LaunchedEffect never dispatches a second skip for it — the page
    //      table's arms are never reached on this path.
    //
    //  (ii) RUBBER-BAND-then-over-swipe (the genuine path, reaches 0/4):
    //      no skip is in flight (`skipDispatchedThisCycle == false` — e.g. the
    //      user swiped past a queue boundary where `hasPrev`/`hasNext` is
    //      false, or session is inactive) and a subsequent swipe carries the
    //      pager to page 0 or 4 before the FIRST rubber-band's
    //      `animateScrollToPage` completes (a cancelled/superseded animation
    //      can transiently report `isScrollInProgress == false`, re-entering
    //      this block). THIS is the sequence `settleAction(0, ...)` /
    //      `settleAction(4, ...)` unconditionally resolving `RubberBand`
    //      guards — `ProcessionLogicTest`'s stranding-hazard tests are the
    //      pure-level proof for exactly this path.
    //
    //  (iii) NO-OP-ADVANCE UNDER RepeatMode.ONE:
    //      a forward settle at page 3 (swipe OR the
    //      next-button — `onSkipNext` routes through this same effect)
    //      dispatches SkipNext, but `QueueManager.advance()` is an explicit
    //      no-op under ONE — the round-trip publishes a snapshot whose
    //      displayOrder/currentDisplayIndex/repeatMode are all UNCHANGED, so
    //      `processionWindow.rebindKey` cannot change and a rebind-key-only
    //      recenter never fires: the pager stranded at page 3 with
    //      `skipDispatchedThisCycle` latched (reset only at center), making
    //      every subsequent settle a no-op. Cured twice over: (1) the recenter
    //      key widened with `queueSnapshot.currentGeneration` (Law S2 — USB
    //      engine-coordinator path only; the heretical revision does not rise on a
    //      no-op) and (2) the dispatch-site direct recenter in the SkipNext
    //      arm below (both paths — the ONE no-op needs no engine confirmation
    //      to be content-safe). The leaked `manualSkipInFlight` is cleared at
    //      the dispatch-site recenter (both paths) and by the recenter effect's
    //      no-rebind-pending conditioned clear (USB).
    //
    //  (iv) RECENTER REFUSED BY A FINGER ALREADY DRAGGING:
    //      swipe #1 dispatched and holds the latch; a second
    //      swipe is mid-drag when the engine's confirming snapshot changes the
    //      recenter effect's keys. Its one `scrollToPage` asks at Default priority
    //      and the drag holds the scroll mutex at UserInput, so the call is
    //      refused, and the effect does not fire again (its keys already changed).
    //      The pager then rests off centre with the latch held and a rebind
    //      pending (staged quintuple != derived) — a permanent
    //      strand: no art-with-badge, the old track still sounding, every later
    //      skip a no-op. Cured at the next rest: `settleAction` returns `Recenter`
    //      (latch held, page off centre, rebind pending) and the arm below snaps
    //      to centre without dispatching or writing either latch. That swipe is
    //      spent; the next one skips. Content-identical cycles (no rebind
    //      pending) are not reached — they keep the window noted at the
    //      repeat-one dispatch-site snap.
    LaunchedEffect(pagerState.isScrollInProgress) {
        if (pagerState.isScrollInProgress) return@LaunchedEffect
        // Exactly-once gate. Cancellation
        // of an in-flight animateScrollToPage (e.g. from a rapid second tap)
        // flips isScrollInProgress false transiently mid-cycle; absent this gate
        // the dispatch re-fires for each transient flip. The gate now lives in
        // settleAction (`skipInFlight`): a held latch resolves to None, or to
        // Recenter when a rebind is pending and the pager rests off centre.
        val action = settleAction(
            page = pagerState.currentPage,
            hasPrev = displayedPrev != null,
            hasNext = displayedNext != null,
            sessionActive = isSessionActive,
            skipInFlight = skipDispatchedThisCycle,
            rebindPending = stagedTrackKey.value != liveRebindKey,
        )
        when (action) {
            SettleAction.SkipPrevious -> {
                skipDispatchedThisCycle = true
                manualSkipInFlight = true  // Guard swipe-driven skips too
                // The stage's surge direction truth (an EVENT): the pager's own dispatch names the direction.
                luminousSignals.skipDispatchDir = -1
                luminousSignals.skipDispatchCount++
                viewModel.skipPrevious()
                // Pager stays at the settled page — engine confirmation snaps to center
            }
            SettleAction.SkipNext -> {
                skipDispatchedThisCycle = true
                manualSkipInFlight = true  // Guard swipe-driven skips too
                if (liveRepeatMode == RepeatMode.ONE) {
                    // Under repeat-one a forward skip is an engine no-op with a ratified same-track restart (below):
                    // a KNOWN restart for the stage's whip, and no change to name a direction for.
                    luminousSignals.restartCount++
                } else {
                    luminousSignals.skipDispatchDir = 1
                    luminousSignals.skipDispatchCount++
                }
                viewModel.skipNext()
                // Pager stays at the settled page — engine confirmation snaps to center
                if (liveRepeatMode == RepeatMode.ONE) {
                    // Under RepeatMode.ONE a forward skip is an
                    // engine no-op with a ratified same-track restart — no
                    // rebind can come, and NEITHER content nor generation is
                    // guaranteed to change on the confirming snapshot: the
                    // HERETICAL path raises its QueueSnapshot's revision only
                    // when the entries or the current index change
                    // (PlaybackService.currentSharedQueueSnapshot), and an
                    // identical snapshot is deduped by the StateFlow before the
                    // composable ever recomposes. Waiting for engine
                    // confirmation here means waiting forever on that path. So recenter DIRECTLY:
                    // every slot the snap traverses displays the current track
                    // (the ONE freeze feature), making the instant return
                    // content-invisible. The manual latch is cleared here for
                    // the same no-rebind-coming reason. The engine's
                    // eventual publish (generation-bumped on the USB path,
                    // deduped-identical on the heretical path) finds the pager
                    // already home — the recenter effect's center guard no-ops.
                    manualSkipInFlight = false
                    // A
                    // direct scrollToPage HERE suspends inside this effect,
                    // whose key (isScrollInProgress) the snap itself flips —
                    // the restart cancels the snap mid-flight, and with
                    // skipDispatchedThisCycle reset only at center and no
                    // generation bump ever coming on the heretical path, the
                    // NEXT swipe goes dead until the pager drifts home. Launch
                    // on the composition scope instead: the coroutine survives
                    // this effect's restart. Double-recenter with the gen-key
                    // effect (USB) is idempotent — same target page, scroll
                    // mutex serializes. A user grab mid-snap still wins the
                    // mutex (UserInput priority) — that residual is the known,
                    // accepted window. It stays true
                    // for THIS content-identical cycle (no rebind is pending, so
                    // nothing is owed). A refused recenter on a content-changing
                    // cycle is re-asserted at rest by the Recenter arm below.
                    coroutineScope.launch {
                        pagerState.scrollToPage(PROCESSION_CENTER_PAGE)
                    }
                }
            }
            SettleAction.RubberBand -> {
                // No prev/next track, no session, or a 0/4 stranding recovery —
                // rubber-band back to center. Directly suspended (not
                // coroutineScope.launch) — this LaunchedEffect body is already a
                // coroutine; matches the pre-widen call shape verbatim.
                manualSkipInFlight = false  // P3: clear on rubber-band
                pagerState.animateScrollToPage(
                    PROCESSION_CENTER_PAGE,
                    animationSpec = spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow),
                )
            }
            SettleAction.Recenter -> {
                // The recenter a dragging finger refused,
                // re-asserted at the rest (sequence (iv) above). Third recenter site,
                // beside the recenter effect and the repeat-one dispatch-site snap in
                // the SkipNext arm; launched on the composition scope for that snap's
                // reason. Writes NEITHER latch and calls nothing on the view model.
                Log.d(NOW_PLAYING_TAG, "recenter re-asserted at settle (page=${pagerState.currentPage}, rebind pending)")
                coroutineScope.launch {
                    pagerState.scrollToPage(PROCESSION_CENTER_PAGE)
                }
            }
            SettleAction.None -> Unit  // Already home.
        }
    }

    val voxDims = LocalVoxDimensions.current

    // registry.H4-rm — reduce-motion read. Mirrors CantorDissolution.kt:311 exactly.
    // Collapse vignette fade to snap() when the OS animate-transition scale is zero.
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            1f,
        ) == 0f
    }

    Box(
        modifier = modifier.fillMaxSize(),
    ) {
        // The ambient
        // background is suppressed in the Library right pane. Suppressing the whole
        // composable also means its Singularity time/transit writes
        // (`viewModel.setSingularityTimeMs` / `setSingularityTransitState`) do not
        // fire from the embedded instance — only the standalone-tab instance (never
        // embedded) drives those writes, so two live NowPlayingScreen compositions
        // (embedded pane + ShellOverlay.NowPlaying) never double-write this VM state.
        //
        // The OTHER shared-VM write both co-composed instances CAN run concurrently is
        // the ambient-style write-through reconciler (~:601-608 above,
        // `viewModel.setAmbientStyle(BLUR)`) — that one is NOT gated by `embedded` (it
        // runs regardless of which instance owns the ambient render). It is safe under
        // double-fire because it is idempotent: the guard is `ambientStyle != BLUR` on a
        // shared StateFlow, so the first writer's update flips the condition false and
        // the second (or Nth) co-composed instance's LaunchedEffect body never re-enters
        // the write — the flow self-clears after one write, same value both instances
        // would compute.
        if (!embedded) {
            // AmbientBackground reads from staged display state.
            // Internal pendingLayer guard handles rapid track changes.
            AmbientBackground(
                artworkUri = displayedCurrent?.artworkUri,
                trackTitle = displayedCurrent?.title ?: "",
                trackArtist = displayedCurrent?.artist ?: "",
                // L13/F5: in LUMINOUS the displayed style is the mode's own slot. The reconciler above keeps reading
                // the user's `ambientStyle`; the derived style never feeds it.
                style = displayedAmbientStyle,
                // The lit background folds this scrim into its own veil while it is composed.
                scrim = luminousLight == null,
                // The ambient keeps the box it always had (its own geometry, scale and reach are unchanged); the
                // taller stage, lit cover and veil draw over the extra zone, and the ambient's own bottom reach (twice
                // its height) already paints it.
                modifier = if (reachDp > 0.dp) Modifier.padding(bottom = reachDp) else Modifier,
                bottomExtension = 1f - transportAlpha,
                // Wire the ViewModel-hosted
                // Lissajous Drift time anchor. The composable's Choreographer pushes
                // elapsed-ms via setSingularityTimeMs; the same flow is read back via
                // collectAsState to drive the per-frame TextureView Matrix. Survives
                // rotation + track change; resets only on style-change-TOWARD-SINGULARITY
                // (each fresh activation; reset-on-toward closes a sub-frame
                // race between the prior away-reset and DisposableEffect disposal).
                singularityTimeFlow = viewModel.singularityTimeMs,
                onSingularityTick = viewModel::setSingularityTimeMs,
                // Paired with the time flow.
                // ViewModel hosts the per-activation dice-roll outcome.
                singularityTransitFlow = viewModel.singularityTransitState,
                onSingularityTransitRoll = viewModel::setSingularityTransitState,
            )
            // The harness's substrate stand-in (flat or striped
            // colour over the real ambient). It reads the harness options from a CompositionLocal
            // that is null in production, and composes nothing then.
            VerseSubstrateLayer()
            // The background lit by the music. A veil darkens the ambient
            // background behind (to the ambient's own reach), and the cover, cut by the worker's light-field mask, is one
            // plain `drawRect` whose shader composes the two (no offscreen layer; Geometric Canon Amendment VIII). It lives only while the fade or LUMINOUS is live and fades
            // in with the stage; it reads the cover's URI, and of the style only the scrim's last-stop floor (the same one the host
            // scrim takes), so a filmed style keeps its black bottom through the fade; nothing else of the veil reads the style.
            if (luminousLight != null) {
                LuminousLitBackground(
                    light = luminousLight,
                    artworkUri = displayedCurrent?.artworkUri,
                    progress = { luminousProgress },
                    scrimExtension = 1f - transportAlpha,
                    scrimFloor = ambientScrimFloor(displayedAmbientStyle, 1f - transportAlpha),
                    scrimInsetPx = with(LocalDensity.current) { reachDp.roundToPx() },
                )
            }
        }

        // registry.H12 structural scrim — darkening gradient behind the title region.
        // Ensures VoxScreenHeader remains legible when light album-art bleeds into the
        // top of the screen. Depth 80.dp is a gradient-fade sub-bucket sentinel:
        // the aesthetic intent (soft fade behind title) is bucket-invariant; album-art
        // bleed is a function of art content, not screen class. z-order: scrim renders
        // after AmbientBackground, before the Column — VoxScreenHeader sits on top.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(80.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MatteBlack.copy(alpha = 0.45f),
                            Color.Transparent,
                        ),
                    ),
                ),
        )

        // The STAGE, over the
        // WHOLE screen as the mock's window is. It is a root sibling above the ambient, the veil, the lit background and
        // the scrim, and below the content Column, so the header, the picker, the chevron, the seekbar and the
        // transport draw over it (the summoned transport rises by `zIndex` within the Column). It carries no pointer
        // node: its gestures sit on the sibling hosts that carry `stageGestures` (the pager container's layer, the header
        // row's host and the lower zone). Composed only while the fade or LUMINOUS is live, never in the embedded
        // pane (INV-RT-4, INV-RT-7).
        if (!embedded && luminousFading) {
            // The stage votes for the high frame rate while LUMINOUS is shown (no 60 Hz lock).
            val frameRate = if (luminous) Modifier.preferredFrameRate(FrameRateCategory.High) else Modifier
            Box(modifier = Modifier.fillMaxSize().then(frameRate).graphicsLayer { alpha = luminousProgress }) {
                // The surge's inputs, derived per tick by the stage from the engine's published truth: the prewarm
                // window opening, a Passage really mixing, a session start in flight, and the display index's move.
                SideEffect {
                    luminousSignals.prewarmActive = (queueSnapshot?.transitionActivity
                        ?: TransitionActivityState.INACTIVE) != TransitionActivityState.INACTIVE
                    luminousSignals.crossfading = queueSnapshot?.transitionPolicy == TransitionPolicy.CROSSFADE
                    luminousSignals.sessionStarting = isSessionStarting
                    luminousSignals.sessionActive = isSessionActive
                    luminousSignals.displayIndex = currentDisplayIndex
                    luminousSignals.entryId = displayOrder.getOrNull(currentDisplayIndex)?.entryId ?: -1L
                    luminousSignals.queueSize = displayOrder.size
                }
                if (luminousLight != null) {
                    LuminousStage(
                        reader = viewModel.luminousReader,
                        running = luminous,
                        enginePlaying = { isSessionActive && !isPaused },
                        light = luminousLight,
                        signals = luminousSignals,
                        artworkUri = displayedCurrent?.artworkUri,
                        fallbackArtist = displayedCurrent?.artist ?: "",
                        variant = luminousVariant,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            // The hush and the grain, over the
            // stage and in no layer, down to the ambient's own reach, so they end where the ambient does and no edge
            // shows at the box's bottom. Above the stage and below the content column, as they were inside the stage.
            if (luminousLight != null) {
                LuminousHushAndGrain(light = luminousLight, progress = { luminousProgress })
            }
        }

        // BoxWithConstraints reads post-inset canvas (insets are consumed UPSTREAM at
        // Scaffold.innerPadding in MainActivity.kt:1403; do NOT add windowInsetsPadding
        // here — would double-consume). Typography line heights are sp-derived (fontScale-
        // correct via LocalDensity); the title block and times row are measured below by the text measurer.
        // resolveNowPlayingBudget returns scaled play-button-cluster + scrubber + computed artworkFraction;
        // consumed by helpers via LocalNowPlayingBudget.
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().onPlaced { chevronHostRootTopPx = it.positionInRoot().y.roundToInt() },
        ) {
            // The solve sees exactly the canvas it saw before the content reached under the bar (`maxHeight` is
            // taller by `reachDp`, which is 0 at rest and in the embedded pane).
            val canvasHeightDp = maxHeight.value - reachDp.value
            val contentWidthDp = maxWidth.value - 2f * voxDims.horizontalPadding.value
            // The queue rail's label line (a nominal labelSmall figure; the budget reads the measured lines below).
            val timesRowHeightDp = with(LocalDensity.current) {
                MaterialTheme.typography.labelSmall.lineHeight.toDp().value
            }
            // The real rendered height of each line of the title block and of the times row, measured in this
            // composition by one text measurer with the exact styles the lines draw with, single line each, against the
            // content width. No layout-phase state: the budget below sees the final heights in the first frame.
            val textMeasurer = rememberTextMeasurer()
            val density = LocalDensity.current
            val typography = MaterialTheme.typography
            val measuredText = remember(
                textMeasurer, density, typography, voxDims.trackTitleDeltaSp, voxDims.artistNameDeltaSp, contentWidthDp,
            ) {
                measureNowPlayingText(textMeasurer, density, typography, voxDims, contentWidthDp)
            }
            val resolved = resolveNowPlayingBudget(
                canvasHeightDp = canvasHeightDp,
                contentWidthDp = contentWidthDp,
                dims = voxDims,
                text = measuredText,
                // The embedded pane draws no header row (its buttons are not composed), so its strip is the top inset, the lux
                // and the art gap alone.
                headerHeightDp = if (embedded) 0f else INLINE_HEADER_DP,
                // While the sleep-timer countdown row shows under the transport only the cover's room loses it (the tier and
                // the control scale are judged without it), and the cover takes it back when the timer ends (the same
                // composition state that shows the row).
                sleepTimerActive = sleepTimerState is SleepTimerState.Active,
                embedded = embedded,
            )
            // The Player Visualizer band: the stage's own thread, bloom and trails, drawn small in a full-width
            // band centred on the scrubber line, BEHIND the content (the header, the art, the bar and the buttons draw over it). It is the
            // content host's first child: after the scrim and the stage (earlier root siblings), before the content Column, and it shares
            // this host's top (`chevronHostRootTopPx`), so the seekbar's rest top, half the scrubber box and the descent, less that top,
            // are its centre in its parent's pixels (the chevron's own arithmetic), read in the layout phase. The gate: the Display
            // toggle, never the embedded pane, never LUMINOUS (a forcer of off: the stage is then the one poller of the reader). It
            // carries no pointer node and no semantics; at rest it has faded to nothing.
            if (playerVisualizer && !embedded && !luminous) {
                val scrubberHalfPx = with(LocalDensity.current) { resolved.scrubberHeight.roundToPx() } / 2
                SoundingLineBand(
                    reader = viewModel.luminousReader,
                    enginePlaying = { isSessionActive && !isPaused },
                    artworkUri = displayedCurrent?.artworkUri,
                    fallbackArtist = displayedCurrent?.artist ?: "",
                    centreYPx = { seekbarRestTopPx + scrubberHalfPx + descentNowPx() - chevronHostRootTopPx },
                )
            }
            // Canvas-aspect predicate: the minimal gate the queue-open derived clamp
            // (`queueOpenArtScaleTarget` below) needs.
            val landscapeShaped = isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp)
            // On the landscape-shaped canvas (more space for the chevron under the seekbar) the TRANSPORT wrapper descends [LANDSCAPE_TRANSPORT_DROP] further than the seekbar,
            // times `luminousProgress` (seamless), bounded by the navigation inset the screen already reads (the wrapper's
            // bottom at full descent sits at the host's bottom less that inset, so it never leaves the host; insets are read,
            // never consumed). The seekbar, its floors and the Emblem do not move; the chevron's touch limit follows this top.
            val transportDropPx = if (landscapeShaped && !embedded) {
                minOf(with(LocalDensity.current) { LANDSCAPE_TRANSPORT_DROP.roundToPx() }, navInsetPx)
            } else {
                0
            }
            val transportDropNowPx: () -> Int = { (transportDropPx * luminousProgress).roundToInt() }
            // The transport wrapper's whole descent, live and at full: the seekbar's and the drop's, taken together
            // by the wrapper's offset and by the Emblem's floor, which cancels the live term and adds the full one.
            val transportDescentNowPx: () -> Int = { descentNowPx() + transportDropNowPx() }
            val transportDescentFullPx = descendPx + transportDropPx
            // `honestArtDp` recovers the height-derived dp art size from the SHARED `resolved` (the cover is
            // `coverFraction` of the room the measured block leaves, a pure function of canvas HEIGHT and the measured
            // lines, clamped by the width). Sole consumer: the queue-open derived clamp.
            val honestArtDp = resolved.artworkFraction * contentWidthDp
            CompositionLocalProvider(LocalNowPlayingBudget provides resolved) {
        // The column's vertical edge padding (HEADER_TOP_INSET_DP on top, OUTER_BOTTOM_PAD_DP below) is intentional
        // fixed edge padding — not a spacer between elements and not keyed to screen class; the budget reads the same
        // two constants. The column has NO side padding: each child that sits at the content margin takes
        // `padding(horizontal = voxDims.horizontalPadding)` itself (first in its chain, so its measured roots and hit
        // regions are the same as under a padded column), and the header row takes 8dp, so the header buttons sit 8dp from
        // the screen side with their whole boxes inside their parents' bounds.
        //
        // The centre page's swipe-down branch reads the active overlay LIVE
        // (`rememberUpdatedState`): a read captured at the handler's last restart would be stale —
        // long-press
        // (Pipeline card) then a swipe-down past 80dp would open the Charta OVER the card.
        // The Pipeline flip is not a `pointerInput` key, so the read must be live.
        val liveActiveOverlay by androidx.compose.runtime.rememberUpdatedState(activeOverlay)
        // The pager's own scroll predicate, shared with the LUMINOUS stage's drag (same gate, one skip path), read by the stage's
        // three hosts. Declared here, in this restart scope, not at the top of the screen, so it adds nothing to what
        // recomposes per frame of `queueTransition`.
        val pagerScrollEnabled = isSessionActive && !queueBrowseMode && !showingObscura &&
            !chartaOpen && queueTransition < 0.01f
        // ONE definition of the stage's gestures, shared by
        // its three hosts (the pager container, the header row, the lower zone), so one gate and one wiring and the hosts cannot
        // drift. Each host is a SIBLING layer placed by hit order, never an ancestor of anything that takes a touch (11.1: an
        // ancestor `scrollable` on the pager's state eats presses during every settle; a Main-pass swallow on an ancestor cancels
        // its children's taps). Each node instantiates its own modifier nodes from the shared elements. Null outside LUMINOUS and
        // in the embedded pane (INV-RT-7): none of the three Boxes composes there.
        val stageGestures: Modifier? = if (!embedded && luminous) {
            Modifier.luminousStageGestures(
                pagerState = pagerState,
                flingBehavior = pagerFlingBehavior,
                enabled = pagerScrollEnabled,
                onTap = { controls.toggleFromStage() },
                onSwipeUp = { controls.summon() },
            )
        } else {
            null
        }
        // The content margin, as a modifier, for the column's children (the column has no side padding). The pager
        // container is never side-padded (on tablet landscape its corner pair sits 8dp from the screen sides inside
        // it); the pager, the stage's gesture box and the error bubbles each take this margin, so each spans the
        // content width on every layout.
        val contentMargin = Modifier.padding(horizontal = voxDims.horizontalPadding)
        Column(
            // On tabletLandscape
            // the header strip is not reserved — the top padding is the LANDSCAPE_TOP_BREATH_DP
            // band alone ("flush is no-good"), no header row, no lux, no
            // header→pager spacer; the chevron and the overflow button float in the pager Box's
            // top corners below. Off the predicate: HEADER_TOP_INSET_DP on top. The bottom is OUTER_BOTTOM_PAD_DP
            // either way. The top is the same figure `headerStripDp` reserves in the solve — they move together.
            modifier = Modifier.fillMaxSize().padding(
                top = if (resolved.tabletLandscape) LANDSCAPE_TOP_BREATH_DP.dp else HEADER_TOP_INSET_DP.dp,
                bottom = OUTER_BOTTOM_PAD_DP.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val chevronRotation by animateFloatAsState(
                targetValue = if (embeddedAwareCollapsed) 180f else 0f,
                animationSpec = tween(300, easing = EaseInOutCubic),
                label = "chevronRotation",
            )
            // Lever G: the header row, its lux and the header→pager spacer render only OFF
            // tabletLandscape (the `else` of this `if` is the floated pair at the END of the pager
            // container Box below — "} // end queue mode overlay container Box").
            if (!resolved.tabletLandscape) {
            // Header: registry.H1 narrow exception — NowPlayingScreen renders an
            // INLINE header form (not VoxScreenHeader) per the hero-framing
            // exception clause. The exception is binding to screens that meet ALL
            // three criteria: (a) hero element below claims the bulk of vertical
            // canvas; (b) header affordances are redundant (collapse is also
            // gesture-invokable); (c) VoxScreenHeader's row chrome (Material 48dp
            // IconButton floor + spacerSm internal padding) compromises hero canvas.
            //
            // 28dp IconButton + inline Text + lux
            // underline as sibling Box. Total header height ~28dp, in-line buttons
            // and text glyphs centered at the same y-axis. This 28dp posture, not VoxScreenHeader's 37/42/48dp, keeps the fidelity badge
            // from clipping into the seekbar.
            // The row spans the screen less 8dp a side, so the chevron and the picker (28dp boxes) sit 8dp from the top (the
            // column's top inset) and 8dp from their screen side, whole inside the row's bounds.
            Box(modifier = Modifier.fillMaxWidth().padding(horizontal = HEADER_TOP_INSET_DP.dp)) {
                // registry.B2 narrow exception per registry.H1 hero-framing clause:
                // .size(28.dp) preserved on hero-row IconButtons because the row's
                // vertical budget is doctrinally constrained. Touch target accepted
                // at 28dp.
                //
                // The collapse chevron is suppressed in the embedded Library pane —
                // there is nothing to collapse INTO in embedded (no immersive
                // full-bleed state, no bottom nav to fade for). Reachability,
                // verified by source trace (not assumed): the NORMAL/COLLAPSED writers are
                // the header chevron's `onClick` (this one), the tablet-landscape corner chevron's and the inverted
                // entry chevron (Back writes no level), all events; LUMINOUS is written by the entry chevron
                // alone, and stage taps write only the controls' state. The chevrons' two homes are both suppressed in
                // embedded, and the other writers are not composed there — grepped clean.
                // With the button suppressed in embedded, there is
                // NO remaining write path reachable from the embedded pane itself.
                // Collapse state is SHARED `PlaybackViewModel` state: with the write path (this chevron's
                // `onClick`) suppressed in embedded, a standalone-player collapse elsewhere in the app would
                // reach the embedded pane's collapse-gated visuals with NO in-pane recovery. So every
                // collapse-driven visual below (chevron rotation here, the transport-zone Box ~:3256, the
                // slider and TransportControls `isCollapsed` props) branches on `embeddedAwareCollapsed`
                // (= `!embedded && isCollapsed`), and the embedded pane always renders expanded regardless
                // of the shared flag's state: the coupling is severed at the read side. See
                // `embeddedAwareCollapsed`'s declaration, ~:942.
                if (!embedded) {
                    CollapseChevron(
                        rotation = chevronRotation,
                        isCollapsed = isCollapsed,
                        // Steps NORMAL <-> COLLAPSED (read from the VM's own level); inert, and faded out with the
                        // header, in LUMINOUS. The fade layer exists only while fading.
                        onClick = { viewModel.stepChevron() },
                        enabled = !luminous && pagerExitLive,   // Not live while it is still under half drawn on the way out
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .luminousFadeOut(luminousFading) { luminousProgress },
                    )
                }
                // Wordmark AND the collapse chevron AND the ambient-picker/overflow button are all
                // suppressed in the embedded Library right pane.
                if (!embedded) {
                    Text(
                        "+ VOX MACHINA +",
                        style = MaterialTheme.typography.labelLarge.copy(
                            letterSpacing = 4.6.sp,
                            shadow = Shadow(color = MatteBlack, offset = Offset.Zero, blurRadius = 12f),
                        ),
                        color = WarmWhiteAccent,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .luminousFadeOut(luminousFading) { luminousProgress },
                    )
                }
                // The header row is stage in LUMINOUS. The ORDER is load-bearing: the
                // collapse chevron above is still composed in LUMINOUS as a DISABLED `IconButton`, and a disabled clickable swallows
                // taps (device-proven), so this Box is composed after it and is hit first; the picker below is
                // composed after this Box and stays a live button in every state. `matchParentSize`, never `fillMaxSize`: the
                // header Box is unweighted and would grow (INV-RT-1). On tablet landscape there is no header row (the corner pair
                // floats in the pager container, later siblings of the container's own host, unaffected).
                if (stageGestures != null) {
                    Box(modifier = Modifier.matchParentSize().then(stageGestures))
                }
                // Ambient never renders in embedded (the ambient BACKGROUND itself
                // is already suppressed on `embedded`, ~line 1482 area), so this
                // picker button — which exists to choose an ambient style — is
                // meaningless there; suppressed on `embedded`. NOTE: this menu also
                // hosts the Sleep Timer entry (top of the dropdown, above the
                // ambient picker section, Closing Vigil) — the suppression
                // covers the button WHOLE, so INITIATING a timer (opening this
                // menu, picking a duration) requires the standalone player while the
                // embedded pane is open. The suppression does not reach an ALREADY-ACTIVE timer:
                // its countdown badge (~:3427,
                // unconditional, correctly so — it is playback truth) remains
                // visible and clickable (re-opens the dialog to adjust/cancel) in
                // the embedded pane by design. Only the act of starting a fresh
                // timer is standalone-gated, not the timer's ongoing lifecycle.
                if (!embedded) {
                    // Lifted out of the header fade: it stays at the upper right in LUMINOUS, where a pick edits the
                    // mode's own background slot and never `setAmbientStyle`.
                    AmbientStyleMenu(
                        currentStyle = displayedAmbientStyle,
                        onStyleSelected = onAmbientStylePicked,
                        sleepTimerState = sleepTimerState,
                        onSleepTimerClick = { showSleepTimerDialog = true },
                        modifier = Modifier.align(Alignment.CenterEnd),
                        luminous = luminous,
                        luminousVariant = luminousVariant,
                        onVariantSelected = { viewModel.setLuminousVariant(it) },
                        onOpenChange = { controls.onPickerOpenChanged(it) },
                        onShareClick = { viewModel.startShareWitness() },
                        shareEnabled = shareAvailable,
                        shareCrafting = shareCrafting,
                    )
                }
            }
            // Lux underline as sibling Box (registry.H1 hero-framing exception:
            // inline lux instead of VoxScreenHeader-internal lux).
            Box(
                modifier = contentMargin
                    .fillMaxWidth(0.3f)
                    .height(1.dp)
                    .luminousFadeOut(luminousFading) { luminousProgress }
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
            // Header→art gap: the budget's artGap (8dp), the same term the solve reserves.
            Spacer(modifier = Modifier.height(resolved.artGap))
            } // end Lever G `if (!resolved.tabletLandscape)` — header row + lux + spacer

            // Queue mode overlay container — wraps pager + queue rail.
            // Pager fades out as queue fades in. weight(1f) on the Box.
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f).onPlaced {
                    chevronContainerRootTopPx = it.positionInRoot().y.roundToInt()
                    chevronContainerHeightPx = it.size.height
                },
            ) {
            // Carousel — gesture surface + edge peek. Reads live queueSnapshot.
            // Rubber-band fling with slight overshoot for natural feel.
            HorizontalPager(
                state = pagerState,
                // PINNED = 2: the settle-await invisibility argument requires pages 0/4 composed at recenter
                // time, and ±2 art must be prewarmed. Cost: up to 5 art compositions × dual live instance
                // (embedded + standalone). Do NOT revert to 3 pages. No contentPadding: with no visible
                // peeks, the pager keeps its plain unpadded shape.
                beyondViewportPageCount = 2,
                // Side-swipe (track change) suppressed while any overlay is open.
                // The Pressing Sheet: the Charta MUST reach
                // parity with queue/Cantor — track-change stays live around the Charta otherwise,
                // so a down-swipe leaks to the pager (opening) and side-swipes change track while
                // the surface is open. `!chartaOpen` closes both: the pager is suppressed the instant
                // chartaOpen flips (at the vertical-drag threshold) and stays suppressed while open.
                userScrollEnabled = pagerScrollEnabled,
                flingBehavior = pagerFlingBehavior,
                // The art pager, its title and the fidelity readout fade out over 300 ms in LUMINOUS (L2). It STAYS
                // COMPOSED: it is the one skip path (the stage drives it).
                modifier = Modifier
                    .fillMaxSize()
                    .then(contentMargin)
                    .luminousFadeOut(luminousFading) { luminousProgress }
                    .then(
                        // The exit window: the stage layer is already gone and the pager is fading back in; a press while it is
                        // under half drawn is swallowed (no summon: we are leaving LUMINOUS), so its taps and vertical gestures (inside
                        // its pages) never act unseen. On the pager itself, so it covers exactly what is drawn at `1 - progress`, not
                        // the corner chevron, the picker or the error bubbles that share its container. Attached only while leaving
                        // (INV-RT-7).
                        if (!luminous && luminousFading && !pagerExitLive) Modifier.swallowPresses() else Modifier,
                    ),
            ) { page ->
                // Page content from staged display state — five slots.
                val display = when (page) {
                    0 -> displayedPrev2; 1 -> displayedPrev; 2 -> displayedCurrent
                    3 -> displayedNext; 4 -> displayedNext2; else -> null
                }
                val offsetFrac = ((pagerState.currentPage - page) +
                    pagerState.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
                // Whole-page ramp, UNCONDITIONAL: there is no second (art-scoped ghost) transform layer
                // to collide with, so this is the ONLY transform any page carries.
                val pageScale = lerp(start = 0.85f, stop = 1f, fraction = 1f - offsetFrac)
                val pageAlpha = lerp(start = 0.4f, stop = 1f, fraction = 1f - offsetFrac)

                // Rack-focus artwork painter — consumed by CantorDissolution modern path (API 31+).
                //
                // URI-level null guard: rememberAsyncImagePainter(null) returns a non-null
                // Painter in Empty/Error state that would defeat the bottom-layer null-guard
                // `if (albumArtPainter != null && bottomAlpha > 0f)`. The guard sits
                // at the URI level, not the painter level.
                //
                // Compose composable-call rules require rememberAsyncImagePainter to be called
                // unconditionally (it uses `remember` internally). We call it always, passing the
                // nullable URI, then null-out the result assignment when the URI is null. This
                // satisfies both the Compose call-site rule and the URI-level null guard:
                //
                //   asyncPainter  — always-called, always non-null Painter object
                //   albumArtPainter — nullable: non-null only when artworkUri is non-null
                //
                // Crossfade is OFF (Coil 3 default for rememberAsyncImagePainter); no
                // ImageRequest.Builder().crossfade(true) is inherited — verified: the project's
                // only crossfade(true) call is at NowPlayingScreen.kt:4549 (TrackArtworkCard's
                // SubcomposeAsyncImage) and does not share state with this painter.
                val artworkUri = display?.artworkUri
                // allowHardware(false) breaks the GrallocUploadTh /
                // binder UAF for the CantorDissolutionRackFocus bottom layer. The request is
                // remember-keyed to artworkUri so it rebuilds only on URI change, not per recompose.
                // context is hoisted at NowPlayingScreen composable scope (line 1452).
                val artworkRequest = remember(artworkUri) {
                    artworkUri?.let {
                        ImageRequest.Builder(context).data(it).allowHardware(false).build()
                    }
                }
                val asyncPainter = rememberAsyncImagePainter(model = artworkRequest)
                val albumArtPainter = if (artworkUri != null) asyncPainter else null

                Column(
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = pageScale; scaleY = pageScale; alpha = pageAlpha
                    }.then(
                        // Center index is 2 of 5: a site keyed to another index would leave this gesture-handler
                        // gate live on a non-center page.
                        // The vertical gestures (queue, Charta, Pipeline) are off in LUMINOUS;
                        // swipe-up belongs to the controls.
                        if (page == PROCESSION_CENTER_PAGE && !luminous) Modifier
                            // Cantor Obscura: vertical-drag (queue enter/exit)
                            // suppressed while obscura open. showingObscura is in the keys so
                            // the block restarts on flip. Early-return at top of gesture body
                            // prevents accumulated-drag from updating while obscura is active.
                            //
                            // Swipe-down past threshold with
                            // NO overlay active opens the Charta (chartaOpen is in the keys so the
                            // block restarts on flip, mirroring showingObscura). Swipe-up while
                            // the Charta is open dismisses it — guarded ahead of the queue-exit
                            // branch below so a swipe-up from the Charta does NOT fall through to
                            // `queueBrowseMode = false` (queueBrowseMode is already false whenever
                            // chartaOpen is true, by overlay exclusivity, so that branch would no-op
                            // anyway — the explicit guard exists for doctrinal clarity and to
                            // short-circuit before any future queue-branch logic could observe
                            // a live chartaOpen).
                            .pointerInput(canEnterQueueMode, queueBrowseMode, showingObscura, chartaOpen) {
                                var accumulated = 0f
                                detectVerticalDragGestures(
                                    onDragStart = { accumulated = 0f },
                                    onDragEnd = { accumulated = 0f },
                                    onDragCancel = { accumulated = 0f },
                                ) { _, dragAmount ->
                                    if (showingObscura) return@detectVerticalDragGestures
                                    accumulated += dragAmount
                                    if (accumulated < -80f && chartaOpen) {
                                        // Swipe-up dismisses the Charta — must be checked before
                                        // the queue-enter branch below so opening the Charta never
                                        // races a queue-entry on the same upward swipe.
                                        chartaOpen = false
                                        accumulated = 0f
                                    } else if (accumulated < -80f && canEnterQueueMode) {
                                        // Single-writer mutator opens the queue and clears
                                        // every sibling overlay flag (obscura already false due to
                                        // the guard above; the mutator's clear is stated here for
                                        // doctrinal clarity, mirroring the prior FORCER comment).
                                        openOverlay(Overlay.QUEUE)
                                        accumulated = 0f
                                    }
                                    if (accumulated > 80f && queueBrowseMode) {
                                        queueBrowseMode = false
                                        accumulated = 0f
                                    } else if (accumulated > 80f && liveActiveOverlay == Overlay.NONE) {
                                        // Swipe-down with no overlay active opens the Charta. The
                                        // overlay is read LIVE (see `liveActiveOverlay` above): the
                                        // Pipeline card is not a key of this block, so a captured
                                        // read went stale after a long-press.
                                        openOverlay(Overlay.CHARTA)
                                        accumulated = 0f
                                    }
                                }
                            }
                            // Cantor Obscura: background tap dismisses obscura
                            // when open (X-button remains the explicit affordance inside the
                            // panel; this is the implicit outside-tap dismiss). showingObscura
                            // added to keys so block restarts on flip. Long-press still suppressed
                            // while obscura open.
                            //
                            // Tap while the Charta is open
                            // dismisses it (chartaOpen added to keys, checked ahead of the queue
                            // tap-dismiss branch — mirrors the showingObscura precedence above).
                            .pointerInput(queueBrowseMode, showingObscura, chartaOpen) {
                                detectTapGestures(
                                    onTap = {
                                        // Obscura wins precedence: any tap reaching this
                                        // column-level handler is outside the cantor square
                                        // (the panel intercepts taps inside its own bounds).
                                        if (showingObscura) {
                                            dismissCantor()
                                            return@detectTapGestures
                                        }
                                        if (chartaOpen) {
                                            chartaOpen = false
                                            return@detectTapGestures
                                        }
                                        if (queueBrowseMode) queueBrowseMode = false
                                    },
                                    onLongPress = {
                                        // Pipeline card: long-press to LATCH open.
                                        // Guard: while obscura is open, long-press is inert.
                                        if (showingObscura) return@detectTapGestures
                                        // Guard while the
                                        // Charta is open, mirroring the showingObscura guard above
                                        // — a long-press reaching this handler while the Charta is
                                        // open would otherwise silently swap Charta -> Pipeline
                                        // (the same tap-in-overlay guard-asymmetry class
                                        // as for the tile tap/queue pair).
                                        if (chartaOpen) return@detectTapGestures
                                        if (!queueBrowseMode) {
                                            pipelineView.performHapticFeedback(
                                                HapticFeedbackConstants.LONG_PRESS
                                            )
                                            openOverlay(Overlay.PIPELINE)
                                            // Notify SanctumWriter — axis='ui_gesture'
                                            // value='integrity_open' row drives Verifiable Chain laurel.
                                            viewModel.notifyIntegrityPanelOpened()
                                        }
                                    },
                                )
                            }
                        else Modifier
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (display != null) {
                        val vinylSpinPeriodMs = if (page == PROCESSION_CENTER_PAGE) computeVinylSpinPeriodMs(staticDiag.source) else 10_000
                        if (page == PROCESSION_CENTER_PAGE) {
                            // Center page — art + queue rail container.
                            // graphicsLayer scale shrinks art visually without
                            // affecting layout, so metadata below never moves.
                            //
                            // Queue-open shrink: a recede baseline plus a DERIVED squat clamp. The clamp addresses the queue rail
                            // colliding with the shrunk album art. The queue-open shrink target below
                            // (feeding BOTH existing shrink sites — RackFocusArt and
                            // TrackArtworkCard/AlbumArtVignette — from this ONE derivation) is
                            // `queueOpenArtScale`, gated on the MINIMAL predicate it needs —
                            // `landscapeShaped` (the canvas-aspect check): the fixed 0.55 is the
                            // ceiling and stays INERT wherever it already frees enough room
                            // for the queue rail; at a squat aspect where 0.55 would leave
                            // the rail colliding with the art (witnessed at
                            // 1280×650), the art concedes exactly enough to clear
                            // `railHeightDp + margin`, floored so a pathological rail can
                            // never erase the art (see ProcessionLogic.queueOpenArtScale's
                            // KDoc for the full derivation + both geometries' numbers).
                            // Portrait/narrow mode keeps the LITERAL 0.55 (byte-identity —
                            // portrait's queue-open geometry never collided).
                            //
                            // On `resolved.tabletLandscape` — the SAME composite predicate
                            // Levers A/B/C were solved under, surfaced on the budget so this
                            // site cannot disagree with it — the clamp's floor is derived
                            // (`tabletLandscapeQueueOpenArtScaleFloor`) so the art may concede
                            // as far as the rail needs, never below LANDSCAPE_QUEUE_OPEN_ART_MIN_DP.
                            // A fixed 0.35 floor would leave the rail 8–24dp INTO the art at 1024×640.
                            // Every other landscape call passes the
                            // constant verbatim (INV-RT-9).
                            val queueOpenArtScaleTarget = if (landscapeShaped) {
                                val railHeightDp = queueOpenRailHeightDp(
                                    queueThumbnailWidthDp = voxDims.queueThumbnailWidth.value,
                                    labelLineHeightDp = timesRowHeightDp,
                                )
                                queueOpenArtScale(
                                    honestArtDp = honestArtDp,
                                    railHeightDp = railHeightDp,
                                    floor = if (resolved.tabletLandscape) tabletLandscapeQueueOpenArtScaleFloor(honestArtDp)
                                            else QUEUE_OPEN_ART_SCALE_FLOOR,
                                )
                            } else {
                                0.55f
                            }
                            // Vignette is hidden whenever the obscura is open (cantorProgress
                            // gates it via rackFocusMiddleAlpha/legacyCurtainScrimAlpha below).
                            // Antiphon — continuous handoff between vignette and scrim on a shared
                            // dimming budget. Both paths use the Antiphon mapping fed by their
                            // respective scrim formulas:
                            //   API 31+: resolveVignetteAlphaFromScrim(rackFocusMiddleAlpha(progress))
                            //   API 29–30: resolveVignetteAlphaFromScrim(legacyCurtainScrimAlpha(progress))
                            // The legacy path has a real scrim layer, so no Suppression fallback is needed.
                            // ONE live progress for the Cantor rite: the dissolution takes this same State
                            // (its guard is `visible || progress > 0`), so the card's draw-phase reads below
                            // and the dissolution's composition see the same value in the same frame, on the
                            // open's first frame, the close's last, interruptions and the reduce-motion snap.
                            val cantorProgress = rememberCantorProgress(showingObscura)
                            // The modern dissolution is drawing exactly while this holds (its own guard is
                            // `visible || progress > 0`). The legacy curtain composes when its progress is
                            // above 0; at progress 0 (the one frame this holds and it does not) the card's
                            // share on that route is lerp(COVER_CARD_ALPHA, 1, 0) = COVER_CARD_ALPHA, the
                            // same as not drawing, so the two predicates never disagree about what shows.
                            val cantorDrawing = { showingObscura || cantorProgress.value > 0f }
                            // Modern route (API 31+) with real art (the painter's request has
                            // succeeded): the dissolution's bottom art and tint cover the card, and the
                            // card/dissolution shares come from cantorModernLayerAlphas. Otherwise
                            // (legacy API 29-30, an artless track, or art not yet loaded) the dissolution
                            // draws no art over the card, so the card itself rises from COVER_CARD_ALPHA to
                            // opaque with the live progress and the dissolution's layers stay unfaded.
                            val artPainterState by asyncPainter.state.collectAsStateWithLifecycle()
                            // The route is LATCHED on the frame the dissolution starts drawing
                            // (`remember(drawingNow)` recomputes only on the false -> true and
                            // true -> false edges), so a Coil Success arriving mid-dissolve changes
                            // nothing until the next open. It is also read against the LIVE painter
                            // state: if the art is lost mid-dissolve (a track advance to a cold-cache
                            // cover) the route falls back to the card-rises route, so the card (never
                            // below COVER_CARD_ALPHA there) is still the cover: a shift, never a hole.
                            // The card's share, the vignette, CantorDissolution's coverAlpha and its
                            // painter all read this ONE effective value.
                            val drawingNow = cantorDrawing()
                            val latchedCovers = remember(drawingNow) {
                                drawingNow && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                    albumArtPainter != null &&
                                    artPainterState is AsyncImagePainter.State.Success
                            }
                            val dissolutionCoversCard = latchedCovers &&
                                artPainterState is AsyncImagePainter.State.Success
                            // The cover card's share of the stack right now, whichever form the card
                            // takes (the centre card, or RackFocusArt as its group factor).
                            val cardShare = {
                                if (!cantorDrawing()) {
                                    COVER_CARD_ALPHA
                                } else if (dissolutionCoversCard) {
                                    cantorModernLayerAlphas(COVER_CARD_ALPHA, cantorProgress.value).card
                                } else {
                                    lerp(COVER_CARD_ALPHA, 1f, cantorProgress.value)
                                }
                            }
                            val vignetteAlpha by animateFloatAsState(
                                targetValue =
                                    resolveVignetteAlphaFromScrim(
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                            rackFocusMiddleAlpha(cantorProgress.value)
                                        else
                                            legacyCurtainScrimAlpha(cantorProgress.value)
                                    ),
                                animationSpec = if (reduceMotion) snap() else tween(150, easing = EaseInOutCubic),
                                label = "vignetteAlpha",
                            )

                            // Currently-playing Song for the
                            // Charta's bibliographic content. Same resolution pattern as the tile's
                            // onClick handler (queueSnapshot.currentTrack.id -> allSongsSnapshot
                            // lookup); derived once per recomposition here so both the reveal driver
                            // and its content block share one lookup.
                            //
                            // Network branch: a network track (sentinel
                            // id 0L, http/https uri) has no library row, so the snapshot lookup is
                            // structurally null; deriveNetworkChartaSong builds the display carrier
                            // from the stream's own decoded tags (staticDiag.source.streamTags) with
                            // DIDL fields as fallback. Keyed additionally on uriString (all network
                            // tracks share id 0L — id alone cannot see a network→network advance) and
                            // on staticDiag.source/trackUri so the carrier upgrades from DIDL-only to
                            // stream-tag truth when the session's probe lands.
                            val chartaSong = remember(
                                queueSnapshot?.currentTrack?.id,
                                queueSnapshot?.currentTrack?.uriString,
                                allSongsSnapshot,
                                staticDiag.source,
                                staticDiag.trackUri,
                            ) {
                                val track = queueSnapshot?.currentTrack
                                when {
                                    track == null -> null
                                    track.id == 0L -> deriveNetworkChartaSong(
                                        currentTrack = track,
                                        source = staticDiag.source,
                                        diagTrackUri = staticDiag.trackUri,
                                    )
                                    else -> allSongsSnapshot.firstOrNull { it.id == track.id }
                                }
                            }

                            // Charta-scoped pressing-provenance carrier, keyed
                            // off the SAME id source as chartaSong (queueSnapshot?.
                            // currentTrack?.id) — NOT a PlaybackViewModel StateFlow.
                            // Note: this produceState is keyed
                            // atomically with chartaSong, but the two are NOT the same
                            // asynchrony class — chartaSong derives synchronously from
                            // allSongsSnapshot (already in memory), while this carrier
                            // requires an async DB read that lands one or more dispatcher
                            // hops later. Under rapid track-skip, the OLD provenance value
                            // is retained across the key change until that read completes —
                            // a real frame-race, NOT closed by key-sharing alone. What
                            // closes it is the SYNCHRONOUS id-guard in ChartaTagColumn
                            // below (provenance?.takeIf { it.id == song.id }): any stale
                            // frame where the carrier's id has not yet caught up to the
                            // displayed song's id renders NO provenance rows (honest
                            // absence), never a different track's rows beside the current
                            // title. Nullable: track-absent / row-pruned -> null -> no rows.
                            val chartaProvenance by produceState<com.voxmachinaaudio.player.data.db.ChartaProvenance?>(
                                initialValue = null,
                                key1 = queueSnapshot?.currentTrack?.id,
                            ) {
                                value = queueSnapshot?.currentTrack?.id?.let { viewModel.chartaProvenance(it) }
                            }

                            // Same carrier discipline as chartaProvenance immediately above: async DAO read keyed off
                            // the SAME queueSnapshot?.currentTrack?.id source. Id-guarded at render time inside
                            // VersoPanel via resolveVersoDisplayPath, the same race-closing shape
                            // prunedChartaProvenance already applies to chartaProvenance.
                            val versoCarrier by produceState<com.voxmachinaaudio.player.data.db.VersoCarrier?>(
                                initialValue = null,
                                key1 = queueSnapshot?.currentTrack?.id,
                            ) {
                                value = queueSnapshot?.currentTrack?.id?.let { viewModel.versoCarrier(it) }
                            }

                            // Same carrier discipline as
                            // chartaProvenance immediately above: async DAO
                            // read keyed off the SAME track-id source, plus
                            // the live normalizationSource (a second key —
                            // the row must also refresh if the listener
                            // flips LN on/off while the SAME track is
                            // playing, which chartaProvenance's single-key
                            // shape has no analogous need for). Id-guarded at
                            // render time exactly like chartaProvenance (see
                            // MeasuredSourceProvenanceRow below).
                            val normalizationSource by viewModel.normalizationSource.collectAsStateWithLifecycle()
                            // The boost disclosure is sink-dependent, so the live sink is a third key.
                            val rgSink by viewModel.rgSink.collectAsStateWithLifecycle()
                            // N5: the DIGITAL disclosure follows the user lever, so the lever max is a fourth key.
                            val digitalLeverMax by viewModel.digitalLeverMax.collectAsStateWithLifecycle()
                            val measuredSourceProvenance by produceState<com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance?>(
                                initialValue = null,
                                queueSnapshot?.currentTrack?.id,
                                normalizationSource,
                                rgSink,
                                digitalLeverMax,
                            ) {
                                value = queueSnapshot?.currentTrack?.id?.let {
                                    viewModel.measuredSourceProvenance(it, normalizationSource)
                                }
                            }

                            // lastCommittedArtworkUri tracks the center page's own art-identity
                            // history, independent of stagedTrackKey (which keys on track IDs,
                            // not art) — this is the "resolved cache key" comparison.
                            // Fires a pull iff artworkUri identity CHANGES
                            // (covers cover→cover, and both null↔URI crossings) AND the commit
                            // that produced the change was latched non-manual (advanceWasManual
                            // == false, read from the outer NowPlayingScreen-scope latch).
                            // Same non-null URI (within-album) and null→null (placeholder stays
                            // the same persistent spinning instance) are BOTH no-ops because
                            // lastCommittedArtworkUri hasn't changed — no re-derivation needed.
                            val lastCommittedArtworkUri = remember { mutableStateOf(display.artworkUri) }
                            var rackFocusActive by remember { mutableStateOf(false) }
                            val rackFocusKey = remember { mutableStateOf<Any?>(null) }
                            var rackFocusOutgoingUri by remember { mutableStateOf<String?>(null) }
                            var rackFocusIncomingUri by remember { mutableStateOf<String?>(null) }
                            // API gate (single derivation point): RackFocusArt's
                            // incoming/outgoing layers call the @RequiresApi(S) blurredAlphaLayer
                            // unguarded. Below API 31 (minSdk=29 — LG G8 is API 29) that crashes.
                            // Gating HERE, at the trigger, means rackFocusActive can never become
                            // true below S — the plain TrackArtworkCard path (existing,
                            // non-crashing) renders instead. No blurredAlphaLayer call inside
                            // RackFocusArt is reachable below S after this gate.
                            val canBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                            // The fire decision is the pure, unit-tested shouldFireRackFocus predicate (see its KDoc
                            // below, mirroring shouldDismissCharta's extraction shape) rather than an inline
                            // `!advanceWasManual && canBlur` condition living only in this composable body.
                            if (shouldFireRackFocus(
                                    newArtworkUri = display.artworkUri,
                                    lastCommittedArtworkUri = lastCommittedArtworkUri.value,
                                    advanceWasManual = advanceWasManual,
                                    canBlur = canBlur,
                                )
                            ) {
                                rackFocusOutgoingUri = lastCommittedArtworkUri.value
                                rackFocusIncomingUri = display.artworkUri
                                rackFocusKey.value = stagedTrackKey.value
                                rackFocusActive = true
                            }
                            // Latch semantics (I6): lastCommittedArtworkUri always advances to the
                            // new identity on ANY identity change, whether or not the pull fired —
                            // manual skip (advanceWasManual == true) and below-API-31 (!canBlur)
                            // are both no-fire faces that still commit the new URI, so the NEXT
                            // identity-change comparison is against the correct baseline.
                            if (display.artworkUri != lastCommittedArtworkUri.value) {
                                lastCommittedArtworkUri.value = display.artworkUri
                            }

                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                if (rackFocusActive && rackFocusKey.value != null) {
                                    // Center-card bypass (I3): RackFocusArt owns both painters
                                    // for the duration of the pull; TrackArtworkCard (+ its Coil
                                    // crossfade) is frozen — not composed — for this frame.
                                    RackFocusArt(
                                        committedKey = rackFocusKey.value!!,
                                        outgoingArtworkUri = rackFocusOutgoingUri,
                                        incomingArtworkUri = rackFocusIncomingUri,
                                        reduceMotion = reduceMotion,
                                        onSettled = { rackFocusActive = false },
                                        groupFade = cardShare,
                                        modifier = Modifier
                                            .fillMaxWidth(resolved.artworkFraction)
                                        .aspectRatio(1f)
                                        // Cantor Obscura tap + pipeline-peek long-press handler.
                                        // combinedClickable owns BOTH gestures here because Compose
                                        // Modifier.clickable consumes the pointer-down event in
                                        // awaitFirstDown for tap detection — once consumed, the
                                        // parent column's detectTapGestures(onLongPress) cannot
                                        // see the down and never fires. Long-press detection therefore lives at the
                                        // artwork-card level.
                                        // Placed BEFORE graphicsLayer so the hit-region is at
                                        // unscaled layout bounds (graphicsLayer scales visually
                                        // but does not affect Compose hit-testing).
                                        .combinedClickable(
                                            onClick = {
                                                // Tapping the tile while the queue is open must dismiss the queue, NOT open
                                                // Cantor (the sibling onLongClick below carries the same guard).
                                                if (queueBrowseMode) {
                                                    queueBrowseMode = false
                                                    return@combinedClickable
                                                }
                                                // Tapping the tile while the Charta is open dismisses it, mirroring the queue guard above:
                                                // a tap in one overlay must not open a different overlay.
                                                if (chartaOpen) {
                                                    chartaOpen = false
                                                    return@combinedClickable
                                                }
                                                val currentTrackId = queueSnapshot?.currentTrack?.id
                                                val currentSong = if (currentTrackId != null)
                                                    allSongsSnapshot.firstOrNull { it.id == currentTrackId }
                                                else null
                                                val tracks = currentSong?.let {
                                                    albumLookup(it, allSongsSnapshot)
                                                }
                                                if (tracks == null) {
                                                    // No-album-metadata path (albumId == 0L sentinel
                                                    // or empty filter — Samsung OEM zero-ID MediaStore
                                                    // rows where Android returns 0L on null ALBUM_ID
                                                    // columns). Filesystem-origin niche formats carry synthetic
                                                    // negative album IDs and do not reach this path.
                                                    // Haptic acknowledgment; no dissolution.
                                                    pipelineView.performHapticFeedback(
                                                        HapticFeedbackConstants.CONTEXT_CLICK
                                                    )
                                                } else {
                                                    // cantorMode MUST be written before
                                                    // showingObscura = true. Reverse ordering produces
                                                    // one recomposition frame with wrong-mode content.
                                                    cantorMode = CantorMode.ALBUM
                                                    // Album-mode primary fields — written before the
                                                    // mutator call so they are already in place when
                                                    // showingObscura flips true (Invariant 1 preserved).
                                                    obscuraAlbumTracks = tracks
                                                    obscuraAlbumName = currentSong.album
                                                    obscuraTargetAlbumId = currentSong.albumId
                                                    // Capture the anchor track-id in
                                                    // lockstep with the album anchor (re-split vs
                                                    // advance discriminator).
                                                    obscuraAnchorTrackId = currentSong.id
                                                    // Artist-mode cross-mode reset: seed artist
                                                    // fields with this session's context so that
                                                    // an ALBUM → ARTIST mode-swap under snapshot-miss
                                                    // falls back to this artist rather than a prior
                                                    // session's stale artist payload.
                                                    obscuraArtistName = currentSong.artist
                                                    obscuraArtistAlbums = artistLookup(currentSong, allSongsSnapshot)
                                                    // Single-writer mutator clears the other overlay flags and opens Cantor.
                                                    openOverlay(Overlay.CANTOR)
                                                }
                                            },
                                            onLongClick = {
                                                // Pipeline card: long-press to LATCH open.
                                                // Suppressed while obscura is open (mutual-exclusion
                                                // policy).
                                                if (showingObscura) return@combinedClickable
                                                // Suppressed while the Charta is open, mirroring the showingObscura guard above.
                                                if (chartaOpen) return@combinedClickable
                                                if (!queueBrowseMode) {
                                                    pipelineView.performHapticFeedback(
                                                        HapticFeedbackConstants.LONG_PRESS
                                                    )
                                                    openOverlay(Overlay.PIPELINE)
                                                    // Notify SanctumWriter — axis='ui_gesture'
                                                    // value='integrity_open' row drives Verifiable Chain laurel.
                                                    viewModel.notifyIntegrityPanelOpened()
                                                }
                                            },
                                        )
                                        .graphicsLayer {
                                            val s = lerp(1f, queueOpenArtScaleTarget, queueTransition)
                                            scaleX = s; scaleY = s
                                            transformOrigin = TransformOrigin(0.5f, 0f)
                                        },
                                    )
                                } else {
                                    TrackArtworkCard(
                                        display = display,
                                        modifier = Modifier
                                            .fillMaxWidth(resolved.artworkFraction)
                                            .aspectRatio(1f)
                                            // Cantor Obscura tap + pipeline-peek long-press handler.
                                            // combinedClickable owns BOTH gestures here because Compose
                                            // Modifier.clickable consumes the pointer-down event in
                                            // awaitFirstDown for tap detection — once consumed, the
                                            // parent column's detectTapGestures(onLongPress) cannot
                                            // see the down and never fires. Long-press detection therefore lives at the
                                            // artwork-card level.
                                            // Placed BEFORE graphicsLayer so the hit-region is at
                                            // unscaled layout bounds (graphicsLayer scales visually
                                            // but does not affect Compose hit-testing).
                                            .combinedClickable(
                                                onClick = {
                                                    // Tapping the tile while the queue is open must dismiss the queue, NOT open
                                                    // Cantor (the sibling onLongClick below carries the same guard).
                                                    if (queueBrowseMode) {
                                                        queueBrowseMode = false
                                                        return@combinedClickable
                                                    }
                                                    // Tapping the tile while the Charta is open dismisses it, mirroring the queue guard above:
                                                    // a tap in one overlay must not open a different overlay.
                                                    if (chartaOpen) {
                                                        chartaOpen = false
                                                        return@combinedClickable
                                                    }
                                                    val currentTrackId = queueSnapshot?.currentTrack?.id
                                                    val currentSong = if (currentTrackId != null)
                                                        allSongsSnapshot.firstOrNull { it.id == currentTrackId }
                                                    else null
                                                    val tracks = currentSong?.let {
                                                        albumLookup(it, allSongsSnapshot)
                                                    }
                                                    if (tracks == null) {
                                                        // No-album-metadata path (albumId == 0L sentinel
                                                        // or empty filter — Samsung OEM zero-ID MediaStore
                                                        // rows where Android returns 0L on null ALBUM_ID
                                                        // columns). Filesystem-origin niche formats carry synthetic
                                                        // negative album IDs and do not reach this path.
                                                        // Haptic acknowledgment; no dissolution.
                                                        pipelineView.performHapticFeedback(
                                                            HapticFeedbackConstants.CONTEXT_CLICK
                                                        )
                                                    } else {
                                                        // cantorMode MUST be written before
                                                        // showingObscura = true. Reverse ordering produces
                                                        // one recomposition frame with wrong-mode content.
                                                        cantorMode = CantorMode.ALBUM
                                                        // Album-mode primary fields — written before the
                                                        // mutator call so they are already in place when
                                                        // showingObscura flips true (Invariant 1 preserved).
                                                        obscuraAlbumTracks = tracks
                                                        obscuraAlbumName = currentSong.album
                                                        obscuraTargetAlbumId = currentSong.albumId
                                                        // Capture the anchor track-id in
                                                        // lockstep with the album anchor (re-split vs
                                                        // advance discriminator).
                                                        obscuraAnchorTrackId = currentSong.id
                                                        // Artist-mode cross-mode reset: seed artist
                                                        // fields with this session's context so that
                                                        // an ALBUM → ARTIST mode-swap under snapshot-miss
                                                        // falls back to this artist rather than a prior
                                                        // session's stale artist payload.
                                                        obscuraArtistName = currentSong.artist
                                                        obscuraArtistAlbums = artistLookup(currentSong, allSongsSnapshot)
                                                        // Single-writer mutator clears the other overlay flags and opens Cantor.
                                                        openOverlay(Overlay.CANTOR)
                                                    }
                                                },
                                                onLongClick = {
                                                    // Pipeline card: long-press to LATCH open.
                                                    // Suppressed while obscura is open (mutual-exclusion
                                                    // policy).
                                                    if (showingObscura) return@combinedClickable
                                                    // Suppressed while the Charta is open, mirroring the showingObscura guard above.
                                                    if (chartaOpen) return@combinedClickable
                                                    if (!queueBrowseMode) {
                                                        pipelineView.performHapticFeedback(
                                                            HapticFeedbackConstants.LONG_PRESS
                                                        )
                                                        openOverlay(Overlay.PIPELINE)
                                                        // Notify SanctumWriter — axis='ui_gesture'
                                                        // value='integrity_open' row drives Verifiable Chain laurel.
                                                        viewModel.notifyIntegrityPanelOpened()
                                                    }
                                                },
                                            )
                                            .graphicsLayer {
                                                val s = lerp(1f, queueOpenArtScaleTarget, queueTransition)
                                                scaleX = s; scaleY = s
                                                transformOrigin = TransformOrigin(0.5f, 0f)
                                                alpha = cardShare()
                                            },
                                        spinPeriodMs = vinylSpinPeriodMs,
                                    )
                                }

                                // True radial vignette — Mission of the True Vignette.
                                // Source-order: after TrackArtworkCard (paints over art),
                                // before CantorDissolution (dissolution paints over vignette).
                                // Modifier mirrors TrackArtworkCard exactly (sibling-modifier-mirror posture).
                                // vignetteAlpha is 0 during obscura open and mode-swap gap —
                                // the vignette is fully retired before rack-focus scrim begins its rise.
                                AlbumArtVignette(
                                    modifier = Modifier
                                        .fillMaxWidth(resolved.artworkFraction)
                                        .aspectRatio(1f),
                                    // Hidden (set directly, not through vignetteAlpha's tween) on the very
                                    // frame the dissolution is composed, where the dissolution's own tint
                                    // stands in for it; otherwise at the card's share.
                                    targetAlpha = if (cantorDrawing() && dissolutionCoversCard) 0f
                                    else vignetteAlpha * cardShare(),
                                    queueTransitionScale = lerp(1f, queueOpenArtScaleTarget, queueTransition),
                                    scaleTransformOrigin = TransformOrigin(0.5f, 0f),
                                )

                                // Queue rail — enters the visual gap freed by art scale-down
                                val displayOrder = queueSnapshot?.displayOrder ?: emptyList()
                                val currentDisplayIdx = queueSnapshot?.currentDisplayIndex ?: -1
                                if (displayOrder.isNotEmpty()) {
                                    androidx.compose.animation.AnimatedVisibility(
                                        visible = queueBrowseMode && queueTransition > 0.5f,
                                        enter = fadeIn(tween(300)) + slideInVertically { it / 2 },
                                        exit = fadeOut(tween(250)) + slideOutVertically { it / 2 },
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth(),
                                    ) {
                                        QueueRail(
                                            displayOrder = displayOrder,
                                            currentDisplayIndex = currentDisplayIdx,
                                            initialDisplayIndex = currentDisplayIdx,
                                            onTrackTap = { rawIndex ->
                                                val currentRawIdx = queueSnapshot?.displayOrder
                                                    ?.getOrNull(queueSnapshot?.currentDisplayIndex ?: -1)
                                                    ?.rawIndex
                                                if (currentRawIdx != null && currentRawIdx != rawIndex) {
                                                    viewModel.jumpToQueueIndex(rawIndex)
                                                }
                                                queueBrowseMode = false
                                            },
                                            onTrackRemove = { entryId ->
                                                viewModel.removeFromQueueByEntryId(entryId)
                                            },
                                            onTrackMove = { fromDisplay, toDisplay ->
                                                viewModel.moveQueueItem(fromDisplay, toDisplay)
                                            },
                                            reorderEnabled = viewModel.queueReorderEnabled
                                                .collectAsStateWithLifecycle().value,
                                        )
                                    }
                                }

                                // Cantor Obscura overlay — CantorDissolution wraps ObscuraPanel.
                                // The dissolution uses CONDITIONAL composition: when cAlpha == 0f
                                // (rest closed), the content layer is removed from composition so
                                // pointer events pass through to the artwork canvas below
                                // (Modifier.graphicsLayer { alpha = 0f } would still hit-test —
                                // taps would be swallowed; conditional
                                // composition is the fix). LazyListState is recreated on each open;
                                // LaunchedEffect(currentlyPlayingTrackId) re-establishes scroll
                                // position via animateScrollToItem. See CantorDissolution.kt:269.
                                //
                                // Source order: AFTER QueueRail AnimatedVisibility so obscura
                                // wins z-fights during compound-state transition windows
                                // (Compose Box stacks children in composition order — later = higher z).
                                //
                                // Modifier mirror: fillMaxWidth(resolved.artworkFraction).aspectRatio(1f)
                                // matches TrackArtworkCard exactly — parent Box is fillMaxWidth()
                                // only; clamp lives on each child.
                                CantorDissolution(
                                    visible = showingObscura,
                                    modifier = Modifier
                                        .fillMaxWidth(resolved.artworkFraction)
                                        .aspectRatio(1f),
                                    // On the modern route the art layers are drawn only when the card
                                    // route covers (the dissolution then matches the artless route exactly).
                                    // The legacy curtain keeps its art backdrop (it starts at 0).
                                    albumArtPainter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                        !dissolutionCoversCard
                                    ) null else albumArtPainter,
                                    progress = cantorProgress,
                                    coverAlpha = if (dissolutionCoversCard) COVER_CARD_ALPHA else 1f,
                                ) {
                                    CantorObscuraPanel(
                                        mode = cantorMode,
                                        albumName = obscuraAlbumName,
                                        albumTracks = obscuraAlbumTracks,
                                        artistAlbums = obscuraArtistAlbums,
                                        artistName = obscuraArtistName,
                                        currentlyPlayingTrackId = queueSnapshot?.currentTrack?.id,
                                        currentlyPlayingAlbumId = obscuraTargetAlbumId,
                                        // Both paths use a transparent panel backed by the
                                        // dissolution-layer scrim. The modern path (API 31+) uses
                                        // the rack-focus middle scrim; the legacy path (API 29–30)
                                        // uses legacyCurtainScrimAlpha. In both cases the panel
                                        // itself omits its own MatteBlack fill.
                                        transparentBackground = true,
                                        onTrackTap = { song ->
                                            // Queue-replacement semantic:
                                            // playing a track from obscura replaces the queue with
                                            // the album and starts at the tapped track's index.
                                            // NOT jumpToQueueIndex — that no-ops when the tapped
                                            // track is not in the current queue.
                                            val requests = obscuraAlbumTracks.map { s ->
                                                com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest(
                                                    id = s.id,
                                                    uriString = s.uri,
                                                    displayName = s.title,
                                                    artist = s.artist,
                                                    album = s.album,
                                                    albumArtUri = s.albumArtUri,
                                                    mimeType = s.mimeType,
                                                    scrobbleMetadata = ScrobbleMetadata.fromSong(s),
                                                )
                                            }
                                            val startIndex = obscuraAlbumTracks.indexOf(song)
                                                .coerceAtLeast(0)
                                            viewModel.startQueuePlayback(requests, startIndex)
                                            dismissCantor()
                                        },
                                        onDismiss = {
                                            // X-dismiss: close obscura only, no effect on
                                            // queueBrowseMode or showPipeline.
                                            dismissCantor()
                                        },
                                        onAlbumClick = {
                                            // Polymorphic library affordance.
                                            // ALBUM mode → AlbumDetail for the displayed album.
                                            // ARTIST mode → ArtistDetail for the displayed artist.
                                            // The caller (MainActivity.onNavigateToArtist) encodes
                                            // the artist name via `android.net.Uri.encode`
                                            // (path-segment-correct, percent-only). Do NOT use
                                            // `URLEncoder.encode` — form-encoder mismatch with
                                            // Nav's path-segment `Uri.decode` collapses literal
                                            // '+' chars to spaces ("Love Live Life+One" → "Love
                                            // Live Life One"). Original cohort
                                            // (AC/DC, Sunn O))), Godspeed You! Black Emperor)
                                            // remains correctly handled by `Uri.encode` (both
                                            // encoders percent-encode '/'). Path-segment vs
                                            // query-param decoder asymmetry.
                                            when (cantorMode) {
                                                CantorMode.ALBUM -> {
                                                    val albumIdToOpen = obscuraAlbumTracks
                                                        .firstOrNull()?.albumId
                                                    dismissCantor()
                                                    if (albumIdToOpen != null) {
                                                        onNavigateToAlbum(albumIdToOpen)
                                                    }
                                                }
                                                CantorMode.ARTIST -> {
                                                    val artistToOpen = obscuraArtistName
                                                    dismissCantor()
                                                    if (artistToOpen != null) {
                                                        onNavigateToArtist(artistToOpen)
                                                    }
                                                }
                                            }
                                        },
                                        onModeSwap = { newMode ->
                                            // Mode-toggle tap — direct commit.
                                            // The CantorObscuraPanel body crossfades
                                            // its LazyColumn between the two modes; the cantor itself
                                            // never dissolves out, so no staging / re-open delay is needed.
                                            // cantorMode is written first; showingObscura
                                            // is already true so no re-open is involved.
                                            val currentTrackId =
                                                queueSnapshot?.currentTrack?.id
                                            val currentSong = if (currentTrackId != null)
                                                allSongsSnapshot.firstOrNull { it.id == currentTrackId }
                                            else null
                                            when (newMode) {
                                                CantorMode.ARTIST -> {
                                                    cantorMode = CantorMode.ARTIST
                                                    if (currentSong != null) {
                                                        obscuraArtistName = currentSong.artist
                                                        obscuraArtistAlbums = artistLookup(currentSong, allSongsSnapshot)
                                                    }
                                                }
                                                CantorMode.ALBUM -> {
                                                    cantorMode = CantorMode.ALBUM
                                                    if (currentSong != null) {
                                                        obscuraAlbumName = currentSong.album
                                                        obscuraAlbumTracks = albumLookup(currentSong, allSongsSnapshot) ?: obscuraAlbumTracks
                                                        obscuraTargetAlbumId = currentSong.albumId
                                                        // ALBUM swap anchors on the
                                                        // playing track (this is the playing album).
                                                        obscuraAnchorTrackId = currentSong.id
                                                    }
                                                }
                                            }
                                        },
                                        onAlbumRowTap = { album ->
                                            // Tap on ObscuraAlbumRow in artist-mode swaps Cantor to
                                            // album-mode for the tapped album. Direct commit —
                                            // no staging, no dissolve.
                                            // Playback is NOT interrupted.
                                            obscuraAlbumName = album.albumName
                                            obscuraAlbumTracks = tracksForAlbum(
                                                albumId = album.albumId,
                                                allSongs = allSongsSnapshot,
                                            )
                                            obscuraTargetAlbumId = album.albumId
                                            // Anchor the re-split guard on the playing
                                            // track ONLY when the tapped album is the playing album.
                                            // For a NON-playing album (the common case — browsing
                                            // the discography), leave the anchor null: a `current`
                                            // emission (advance or a re-split of the *playing* album)
                                            // then falls to the dismiss branch, preserving the
                                            // "advance dismisses a non-playing-album view" behavior and
                                            // NOT yanking the view to the playing album on a re-split.
                                            obscuraAnchorTrackId =
                                                if (currentPlayingTrackId != null &&
                                                    album.albumId == current.first
                                                ) currentPlayingTrackId else null
                                            cantorMode = CantorMode.ALBUM
                                        },
                                    )
                                }

                                // The Pressing Sheet. Source-order:
                                // AFTER CantorDissolution so the Charta wins z-fights during any
                                // compound-state transition window (Compose Box stacks children in
                                // composition order — later = higher z; mirrors CantorDissolution's
                                // own source-order rationale above). Modifier mirrors TrackArtworkCard
                                // / CantorDissolution exactly (sibling-modifier-mirror posture) so the
                                // reveal shares the tile's exact bounds and rounded-corner clip.
                                ChartaReveal(
                                    open = chartaOpen,
                                    song = chartaSong,
                                    reduceMotion = reduceMotion,
                                    modifier = Modifier
                                        .fillMaxWidth(resolved.artworkFraction)
                                        .aspectRatio(1f),
                                    provenance = chartaProvenance,
                                    measuredSourceProvenance = measuredSourceProvenance,
                                    versoCarrier = versoCarrier,
                                    assayResult = assayResult,
                                    assaySampleRateHz = staticDiag.source?.sampleRateHz,
                                    // The StateFlow itself is threaded
                                    // down, NOT a pre-collected value at this
                                    // outer NowPlayingScreen scope — collection
                                    // happens inside AssayLoadingProgress at the
                                    // narrowest possible composable, so the
                                    // ~180-235 emissions over a 15-20s decode
                                    // recompose only that leaf, never this
                                    // giant top-level composable body.
                                    assayProgressFlow = viewModel.assayProgress,
                                )
                            }
                        } else {
                            // Pager peek pages — pages 0/1/3/4, offscreen except during an
                            // active swipe (or the settle-await recenter window). Art-only, sized via
                            // `resolved.artworkFraction`, differentiated ONLY by the shared
                            // whole-page M2 ramp above (unconditional). Vignette
                            // mounted as the center page's sibling-stack so the incoming
                            // artwork already carries its grounding before the
                            // swipe/auto-advance settles — without this, the new art slides
                            // in bare and the vignette only "pops" back when the
                            // staged-display logic shifts the track into displayedCurrent
                            // (center page). Static targetAlpha = 1f: peek pages are
                            // non-interactive, obscura is center-page-exclusive, no
                            // suppression term applies.
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                // Peek pages are off-screen but composed under
                                // beyondViewportPageCount = 2 (invisible correctness —
                                // settle-await stranding guard + ±2 art prewarm; the pages
                                // themselves are never
                                // VISIBLY shown at rest). Their spinning state is gated
                                // on whether the CENTER page's current track is itself a
                                // placeholder:
                                //
                                //   center has art (placeholder NOT visible on the center page):
                                //       peek spinning=false. On skip, peek slides in static; pager
                                //       snaps; the center page's slot — previously the
                                //       SubcomposeAsyncImage success branch — mounts a fresh
                                //       placeholder at rotation=0 for the new no-art track. No
                                //       advanced-phase flash.
                                //
                                //   center is placeholder (no art on the center page):
                                //       peek spinning=true. The center placeholder is persistent
                                //       across no-art→no-art track swaps (same slot, only `display`
                                //       rebinds), so a static peek would visibly snap-into-motion
                                //       at the swap. Keeping peek spinning preserves the prior
                                //       intent: no static→animated discontinuity at no-art→no-art
                                //       boundaries. Residual: peek and center placeholders run on
                                //       independent rememberInfiniteTransitions so their phases
                                //       drift apart — at swap-moment there is a phase-offset step
                                //       (not an acceleration step). True phase-lock would require
                                //       a shared-clock derivation; out of scope.
                                TrackArtworkCard(
                                    display = display,
                                    modifier = Modifier
                                        .fillMaxWidth(resolved.artworkFraction)
                                        .aspectRatio(1f)
                                        .graphicsLayer { alpha = COVER_CARD_ALPHA },
                                    spinPeriodMs = vinylSpinPeriodMs,
                                    spinning = displayedCurrent?.artworkUri == null,
                                )
                                AlbumArtVignette(
                                    modifier = Modifier
                                        .fillMaxWidth(resolved.artworkFraction)
                                        .aspectRatio(1f),
                                    targetAlpha = COVER_CARD_ALPHA,
                                )
                            }
                        }
                    } else if (page == PROCESSION_CENTER_PAGE) {
                        // Idle state — no track loaded
                        Box(
                            modifier = Modifier.fillMaxWidth(resolved.artworkFraction).aspectRatio(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            // Soft radial scrim behind the idle aphorism — darkens the
                            // center of the aphorism's square footprint so the text stays
                            // legible against any ambient (notably SINGULARITY, whose disc
                            // can brighten this zone). Transparent at the box edge so the
                            // ambient remains the visual register; the scrim reads as a
                            // gentle focal pool of darkness, not a hard plate.
                            val aphorismScrim = remember {
                                Brush.radialGradient(
                                    colorStops = arrayOf(
                                        0.00f to MatteBlack.copy(alpha = 0.40f),
                                        0.50f to MatteBlack.copy(alpha = 0.22f),
                                        1.00f to androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                )
                            }
                            Box(modifier = Modifier.matchParentSize().background(aphorismScrim))
                            // registry.A1: VoxAphorism — canonical aphorism component
                            // Source-of-truth dedup.
                            VoxAphorism(text = "the Engine awaits your input")
                        }
                    }
                    if (display != null) {
                        // Metadata branch
                        // (the `else` below, `titleScrollEnabled = false`, inherits the
                        // remap by construction — same if/else pair, no literal needed there).
                        if (page == PROCESSION_CENTER_PAGE) {
                            // Center page — title, artist, diagnostics inside pager
                            // so swipe gesture surface covers the full metadata area.
                            // The cover unit is pinned at the top of the page; resolved.artGap is the MINIMUM
                            // artwork-to-metadata gap (8dp), the same term the solve reserves; the weighted spacer
                            // under it takes whatever room the content width leaves, and the block below sits on the
                            // seek bar. The edge page below takes the same gap and the same weighted spacer.
                            Spacer(modifier = Modifier.height(resolved.artGap))
                            Spacer(modifier = Modifier.weight(1f))
                            // Format change detection — flash fidelity badge on any diagnostic change
                            // eqStatus is not part of formatKey: render.fidelity
                            // updates reactively via diagnosticsPublisher.updateRenderFidelity,
                            // so the flash fires on the actual badge change.
                            val formatKey = remember(staticDiag.source, staticDiag.render) {
                                buildFormatKey(staticDiag.source, staticDiag.render)
                            }
                            var prevFormatKey by remember { mutableStateOf<String?>(null) }
                            val shouldFlashBadge = prevFormatKey != null && formatKey != null && prevFormatKey != formatKey
                            LaunchedEffect(formatKey) { if (formatKey != null) prevFormatKey = formatKey }

                            // crossfadeKey is URI-based (trackKey), not the track id (Long=0 for all network tracks),
                            // so network→network transitions trigger the crossfade animation.
                            // badgeKey is a Long hash of the URI, feeding BitPerfectBadge's
                            // deterministic RNG without changing its Long-arithmetic seeding.
                            val crossfadeKey = remember(queueSnapshot?.currentTrack?.trackKey) {
                                queueSnapshot?.currentTrack?.trackKey
                            }
                            val badgeKeyForTrack = remember(queueSnapshot?.currentTrack?.trackKey) {
                                queueSnapshot?.currentTrack?.badgeKey
                            }
                            // Alpha-only fade by intent: displayedCurrent (line 1162) updates
                            // synchronously on track change, so both Crossfade layers read the
                            // same content and the visible effect is a soft 400 ms alpha pulse.
                            // The targetState parameter is intentionally unused — see the
                            // adjacent TrackDiagnosticsPanel (~line 5184) for the canonical
                            // Animatable+LaunchedEffect alpha-fade pattern this could migrate to.
                            @Suppress("UnusedCrossfadeTargetStateParameter")
                            Crossfade(
                                targetState = crossfadeKey,
                                animationSpec = tween(400, easing = FastOutSlowInEasing),
                                label = "metadataCrossfade",
                            ) { _ ->
                                // Artist-name + title tap entry points.
                                // The artist lambda implements the write-ordering invariant:
                                // cantorMode = ARTIST FIRST, then all artist fields, then
                                // showingObscura = true.
                                // Title-tap entry point
                                // mirrors the artist mechanism: tap → resolve Song from queue
                                // snapshot via displayedCurrent.id, hand to host for picker mount.
                                // Sentinel suppression is applied inside TrackTitleArtistPanel —
                                // artist via isArtistTapSuppressed(artist); title via
                                // titleString.isBlank().
                                // The title Text is
                                // a ScrollableTitleText — overflowing titles can be dragged
                                // horizontally with an alpha-only edge-fade mask. Tap and
                                // long-press handlers are unchanged; residual pager fling
                                // velocity is absorbed inside the helper.
                                TrackTitleArtistPanel(
                                    display = displayedCurrent,
                                    onTitleTap = {
                                        // Resolve full Song from snapshot via displayedCurrent.id
                                        // (mirrors artist pattern at :2344-2345). Null-guarded
                                        // assignment — no labeled / non-local returns.
                                        val id = displayedCurrent?.id
                                        val song = if (id != null)
                                            allSongsSnapshot.firstOrNull { it.id == id }
                                        else null
                                        if (song != null) onAddCurrentSongToPlaylist(song)
                                    },
                                    onTitleLongPress = {
                                        // Pipeline Peek: long-press title to latch open.
                                        // Mirrors artist long-press (gesture parity). Suppressed while obscura is
                                        // open and while queue browse mode is active. Also suppressed
                                        // while the Charta is open (same guard class).
                                        if (!showingObscura && !queueBrowseMode && !chartaOpen) {
                                            pipelineView.performHapticFeedback(
                                                HapticFeedbackConstants.LONG_PRESS
                                            )
                                            openOverlay(Overlay.PIPELINE)
                                            viewModel.notifyIntegrityPanelOpened()
                                        }
                                    },
                                    onArtistTap = { artistName ->
                                        // Resolve the full Song from the snapshot to feed
                                        // artistLookup. displayedCurrent.id is the join key.
                                        val trackId = displayedCurrent?.id
                                        val resolvedSong = if (trackId != null)
                                            allSongsSnapshot.firstOrNull { it.id == trackId }
                                        else null
                                        // Invariant 1: cantorMode BEFORE showingObscura. Payload
                                        // fields are written before the openOverlay() call below
                                        // so they are already in place when showingObscura flips.
                                        cantorMode = CantorMode.ARTIST
                                        // Artist-mode primary fields.
                                        obscuraArtistName = artistName
                                        obscuraArtistAlbums = if (resolvedSong != null)
                                            artistLookup(resolvedSong, allSongsSnapshot)
                                        else emptyList()
                                        // Album-mode cross-mode reset: seed album fields with this
                                        // session's context so that an ARTIST → ALBUM mode-swap
                                        // under snapshot-miss falls back to this album rather than
                                        // a prior session's stale album payload. Also provides the
                                        // correct obscuraTargetAlbumId for the auto-dismiss guard.
                                        if (resolvedSong != null) {
                                            obscuraAlbumName = resolvedSong.album
                                            obscuraAlbumTracks = albumLookup(resolvedSong, allSongsSnapshot) ?: emptyList()
                                            obscuraTargetAlbumId = resolvedSong.albumId
                                            // Seed the anchor track-id in lockstep with
                                            // the cross-mode album fields (playing track), so a later
                                            // ARTIST→ALBUM swap already carries the re-split anchor.
                                            obscuraAnchorTrackId = resolvedSong.id
                                        } else {
                                            obscuraTargetAlbumId = 0L
                                            obscuraAnchorTrackId = null
                                        }
                                        // Single-writer mutator clears every sibling overlay flag and opens Cantor.
                                        // A swipe-down → tap-artist-name sequence routes through openOverlay(CANTOR), which
                                        // clears CHARTA system-wide.
                                        openOverlay(Overlay.CANTOR)
                                    },
                                    onArtistLongPress = {
                                        // Pipeline Peek: long-press artist name to latch open.
                                        // Mirrors artwork-card long-press (gesture parity). Suppressed while obscura is open
                                        // and while queue browse mode is active. Also suppressed
                                        // while the Charta is open (same guard class).
                                        if (!showingObscura && !queueBrowseMode && !chartaOpen) {
                                            pipelineView.performHapticFeedback(
                                                HapticFeedbackConstants.LONG_PRESS
                                            )
                                            openOverlay(Overlay.PIPELINE)
                                            // Notify SanctumWriter — axis='ui_gesture'
                                            // value='integrity_open' row drives Verifiable Chain laurel.
                                            viewModel.notifyIntegrityPanelOpened()
                                        }
                                    },
                                )
                            }
                            // Fade diagnostics in on track change — hides stale
                            // staticDiag while the engine reports new format.
                            val diagAlpha = remember { Animatable(1f) }
                            LaunchedEffect(crossfadeKey) {
                                diagAlpha.snapTo(0f)
                                diagAlpha.animateTo(1f, tween(400, easing = FastOutSlowInEasing))
                            }
                            Box(
                                modifier = Modifier
                                    .graphicsLayer { alpha = diagAlpha.value },
                            ) {
                                TrackDiagnosticsPanel(
                                    source = staticDiag.source,
                                    render = staticDiag.render,
                                    shouldFlash = shouldFlashBadge,
                                    trackKey = badgeKeyForTrack,
                                    // Thread heretical diagnostics for badge routing
                                    pipelineDiag = pipelineDiag,
                                )
                            }
                            // The Steady Flame (cog glow + rotation) is the transition indicator.
                        } else {
                            // Edge page — identical layout to center so the
                            // instant pager recenter on track change is seamless.
                            // graphicsLayer scale/alpha provides visual differentiation.
                            // resolved.artGap and the weighted spacer mirror the center page's.
                            //
                            // Metadata stack differentiated ONLY by the shared whole-page M2 ramp above (0.4 alpha floor).
                            // Mirrors the center-page spacers above — MUST trim together (trimming one without the
                            // other pops the gap on swipe). The title panel reserves the artist line's room, and a
                            // transparent spacer of the readout's height (the budget's own figure) stands where the
                            // centre page's readout is, so the title sits exactly where the centre page's does.
                            Spacer(modifier = Modifier.height(resolved.artGap))
                            Spacer(modifier = Modifier.weight(1f))
                            TrackTitleArtistPanel(display = display, titleScrollEnabled = false)
                            Spacer(modifier = Modifier.height(measuredText.readoutDp.dp))
                        }
                    }
                }
            }

            // Geometric Canon Amendment IV INV-RT-4 is amended BY NAME here; the amendment is TRANSCRIBED in Geometric Canon Amendment
            // VIII (The Luminous State). The structural additions are: (1) the STAGE, a root sibling between the
            // scrim and the content Column (above, composed only while the fade or LUMINOUS is live), and the gesture
            // layer, hosted on three SIBLING Boxes composed only in LUMINOUS (this one, a later sibling of the pager in
            // the pager container; the header row's; the lower zone's, at the chevron's host level, below); (2) the chevron,
            // floating and taking no layout space, hosted at the BoxWithConstraints level (after the Column, below) and
            // placed at this container's bottom, composed only in COLLAPSED and LUMINOUS; (3) the summoned controls are the EXISTING transport: no node of their own, but the
            // transport's swallow Box, while summoned, is raised over the verse band (`zIndex`), swaps its pointer
            // swallow for a non-consuming touch observer, and drops its `disabled()` semantics (below); (4) the
            // pager's vertical gestures, gated on `luminous`; (5) the fade layers on the header chevron, wordmark, lux
            // rule and pager, attached ONLY while `luminousFading` (laws_compendium ui.U2); (6) the LIT BACKGROUND, a
            // later sibling of the ambient background at the root (a plain `drawRect` whose shader composes the cover with the
            // worker's mask field, no offscreen layer, and a veil), composed only while `luminousFading`. Off LUMINOUS the screen, and the embedded pane (INV-RT-7),
            // carry exactly the nodes they did before the stage existed.
            //
            // The stage draws over the WHOLE screen and below the Column, so it cannot catch a touch: its gestures live
            // on three SIBLING layers (canon Amendment
            // VIII), each carrying the one `stageGestures` modifier (declared above the Column): this Box, which fills the pager
            // container (above the pager); the header row's, composed after the collapse chevron and before the picker; and the
            // lower zone's at the chevron's host level (below). A horizontal drag scrolls the PAGER's own state with the
            // pager's own fling (the existing settle dispatch skips: one skip path); a tap toggles the controls (up: hides,
            // hidden: summons); a swipe up summons them; swipe down does nothing.
            // What is stage, and what is not (INV-RT-4). Stage: the header row, the pager container, the gap the descended
            // controls leave, and the hidden seekbar and transport (the lower zone lies over them). NOT stage (a stated limit):
            // the content margins beside the pager container and the seekbar (20 / 24 / 28 dp), the 8 dp strips at the screen sides beside
            // the header row, the 8 dp above the header (the same on tablet landscape), and the rule and spacer under the header;
            // the lyric footprint while the verse host composes
            // (the band takes no swipe, and a tap on it does not summon); and, with the controls up, the control block, which
            // keeps its own touches. Two fingers in two hosts both drive the one pager state: stated, accepted.
            if (stageGestures != null) {
                Box(modifier = Modifier.fillMaxSize().then(contentMargin).then(stageGestures))
            }

            // Engine error/notification banners (charter.§I.1: truth — errors must not be silenced).
            // Overlayed at the bottom of the queue/album-art Box rather than inserted into the
            // main Column flow — stacking bubbles would consume vertical space and push
            // the album art up. This anchor keeps the carousel layout stable; bubbles float over
            // the bottom of the pager container, which is where the fidelity badge sits (the title block is
            // bottom-anchored, so there is no slack under it), for as long as they are shown, with their existing
            // 92%-opaque MatteBlack panel providing readable contrast.
            //
            // Typed-reason network errors flow through the
            // same bubble pipeline. Engine sets EngineError.summary = "<userVisibleCopy()> [E15]"
            // (QueueEventBridge.errorBuild sites), so the bubble surfaces honest typed copy
            // unchanged. No separate typed-error band; no snackbar host.
            //
            // E16 dialog gate above the bubble
            // pipeline: an error carrying DownloadFailureReason.MimeUnverifiable surfaces
            // as the canonical AlertDialog (the server-side recovery copy warrants dialog
            // real estate), never as a bubble. Every other error — E15 TranscodingRejected
            // included — keeps the bubble pipeline byte-identically.
            val mimeUnverifiableError = errors.firstOrNull {
                it.downloadFailureReason is
                    com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason.MimeUnverifiable
            }
            if (mimeUnverifiableError != null) {
                com.voxmachinaaudio.player.ui.components.MimeUnverifiableDialog(
                    reason = mimeUnverifiableError.downloadFailureReason
                        as com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason.MimeUnverifiable,
                    onDismiss = { viewModel.dismissError(mimeUnverifiableError.id) },
                )
            }
            // ALL MimeUnverifiable errors stay off the bubble surface; the dialog shows
            // the first, and dismissing it reveals the next (if any) as the next dialog.
            val bubbleErrors = errors.filterNot {
                it.downloadFailureReason is
                    com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason.MimeUnverifiable
            }
            if (bubbleErrors.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .then(contentMargin)
                        .fillMaxWidth(0.9f)
                        .padding(bottom = voxDims.spacerXs),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
                ) {
                    bubbleErrors.forEach { error ->
                        key(error.id) {
                            DismissibleErrorBubble(
                                error = error,
                                onDismiss = { viewModel.dismissError(error.id) },
                            )
                        }
                    }
                }
            }

            // On tabletLandscape the header row above is gone and
            // its two affordances float here instead — LAST children of the container so they
            // draw over the pager, the rail and the banners, at the corners the header row put
            // them in (registry.H1 tablet-landscape addendum; corner-overlay idiom per
            // TuningStudioShell's close button). 28dp per registry.B2 exception 1. `!embedded`
            // is already inside the predicate; stated for the reader, not the compiler.
            if (resolved.tabletLandscape && !embedded) {
                // The corner chevron steps NORMAL <-> COLLAPSED exactly as the header chevron
                // does (`stepChevron`, never `!collapsed`), and goes with the header: it is NOT composed in LUMINOUS (a
                // disabled clickable would swallow taps over a 28 dp dead zone).
                if (!luminous) {
                    CollapseChevron(
                        rotation = chevronRotation,
                        isCollapsed = isCollapsed,
                        onClick = { viewModel.stepChevron() },
                        modifier = Modifier.align(Alignment.TopStart).padding(horizontal = HEADER_TOP_INSET_DP.dp),
                    )
                }
                AmbientStyleMenu(
                    currentStyle = displayedAmbientStyle,
                    onStyleSelected = onAmbientStylePicked,
                    sleepTimerState = sleepTimerState,
                    onSleepTimerClick = { showSleepTimerDialog = true },
                    modifier = Modifier.align(Alignment.TopEnd).padding(horizontal = HEADER_TOP_INSET_DP.dp),
                    luminous = luminous,
                    luminousVariant = luminousVariant,
                    onVariantSelected = { viewModel.setLuminousVariant(it) },
                    onOpenChange = { controls.onPickerOpenChanged(it) },
                    onShareClick = { viewModel.startShareWitness() },
                    shareEnabled = shareAvailable,
                    shareCrafting = shareCrafting,
                )
            }

            } // end queue mode overlay container Box

            // voxDims.spacerXs: pager-to-seekbar transition gap (6/8/10dp C/R/L).
            // Resolved (trimmed on tabletLandscape).
            Spacer(modifier = Modifier.height(resolved.spacerXs))

            // Scrub state — hoisted for cog scrub animation. This mirror is the cog's own flag: the
            // verse reads the hoisted `seekDisplay.isDragging` (the record below), never this local,
            // and a later reader must not conflate the two.
            var isScrubbing by remember { mutableStateOf(false) }
            var scrubDirection by remember { mutableFloatStateOf(0f) }  // -1 backward, +1 forward, 0 idle
            var tapSeekTrigger by remember { mutableStateOf(0f to 0) }  // (direction, counter)

            // The slider's seek-display record, hoisted
            // so the same truth can be read elsewhere. It is remembered once at screen level, beside
            // the verse feed above: the screen owns it, the slider writes it, the feed
            // reads it through SeekDisplayReader. Nothing at this level reads its state; only
            // ElegantSlider's scope subscribes.

            // On a range-unsupported stream a seek
            // cannot be served by re-positioning — the position readout freezes while
            // the stream re-covers ground (or desyncs).
            // Hold the starting-glow grammar over the transport from
            // seek dispatch until the position visibly moves again, so the frozen
            // window reads as "working," not "stopped." Bounded by a 15s ceiling —
            // the affordance must never latch if the stream stalls terminally.
            // Deliberately NOT queued-intent machinery and NOT a seek-pipeline
            // rebuild: pure presentation over the existing dispatch path.
            var networkSeekSettling by remember { mutableStateOf(false) }
            LaunchedEffect(networkSeekSettling) {
                if (!networkSeekSettling) return@LaunchedEffect
                val baselineMs = positionMs
                withTimeoutOrNull(15_000L) {
                    // ~200ms minimum display
                    // floor — a near-instant re-cover would otherwise flash the
                    // glow for a frame or two, reading as a glitch rather than
                    // an affordance. Position-moved clears are still honored
                    // AFTER the floor (baseline captured above, so a move
                    // during the floor clears immediately once it lifts); the
                    // 15s ceiling is unchanged and spans the floor.
                    delay(200L)
                    snapshotFlow { positionMs }.first { it != baselineMs }
                }
                networkSeekSettling = false
            }
            // Regime exit (stream ended / next track is range-capable) clears the hold.
            LaunchedEffect(networkRangeUnsupported) {
                if (!networkRangeUnsupported) networkSeekSettling = false
            }

            // The summoned controls (the seekbar is in the group
            // and fades with it, at its call below): in LUMINOUS the EXISTING
            // transport row below is summoned, visible iff LUMINOUS and summoned (a hold never forces them visible), on a
            // 300 ms fade. `controlsAlpha` is that fade. Two derived flags (derived, so the fade does not recompose per
            // frame), because what the row LOOKS like and whether it is TOUCHABLE are different questions:
            //  - `controlsShown` (LOOK): the row is visible at all, from the first frame of the fade in to the last frame
            //    of the fade out, and so through a departure from LUMINOUS. It is 0 at rest outside LUMINOUS and in the
            //    embedded pane. It drives the cog's `isCollapsed`, the raise over the verse band and the wrapper's alpha,
            //    so none of them can pop while the row is on screen.
            //  - `controlsTouchLive` (TOUCH): LUMINOUS, summoned, and at least half visible (the chevron's own pattern,
            //    `interactive = transportAlpha < 0.5f`). It drives the swallow lift, the touch observer and the
            //    `disabled()` lift. It drops the instant the controls start to hide, so a nearly invisible row never fires a
            //    button; a press on the row while it is hidden or fading is consumed and summons nothing (the stage zone above
            //    the row takes a TAP and summons).
            // (`controlsVisible`, `controlsAlpha` and `controlsTouchLive` are declared at the top of the screen: the floating chevron follows them too.)
            val controlsShown by remember { derivedStateOf { controlsAlpha > 0f } }

            // The seekbar and the transport wrapper descend by the footprint above the
            // navigation inset times `luminousProgress`, in the PLACEMENT phase only (the lambda reads the animated
            // state there; nothing recomposes per frame), within the Column's own bounds, which reach the screen's bottom.
            // Seamless: 0 at the first frame in, the full descent at LUMINOUS, 0 again at the last frame of a
            // chevron exit; on a player close the reach drops on the first frame, so the descent is 0 from then.
            // Not applied at all when there is no reach (NORMAL, COLLAPSED, the embedded pane).
            // (`descendPx` and `descentNowPx` are declared at the top of the screen: the chevron places by the same one.)
            val descendInLuminous = if (descendPx > 0) {
                Modifier.offset { IntOffset(0, descentNowPx()) }
            } else {
                Modifier
            }

            // The transport wrapper's own descent: the seekbar's plus the landscape-shaped extra drop (0 elsewhere).
            val transportDescend = if (descendPx > 0) {
                Modifier.offset { IntOffset(0, transportDescentNowPx()) }
            } else {
                Modifier
            }

            // The seek bar's colour: the cover's thread colour (also used by the Luminous stage; the load is cached).
            val seekCoverColours = rememberCoverThreadColours(displayedCurrent?.artworkUri, displayedCurrent?.artist ?: "")
            ElegantSlider(positionMs = positionMs, durationMs = durationMs,
                seekDisplay = seekDisplay,
                modifier = contentMargin.then(descendInLuminous).onGloballyPositioned {
                    seekbarRestTopPx = it.positionInRoot().y.roundToInt() - descentNowPx()   // The chevron sits below this seekbar
                }
                    // In LUMINOUS the seekbar, its timestamps and its scope label are the controls' own group,
                    // on the controls' fade; elsewhere it is exactly as it was (alpha 1; its timestamps fade by `isCollapsed`). The
                    // alpha moves no layout, so the measured roots (this seekbar's, the transport wrapper's) are unaffected. TOUCH as the transport's: live
                    // (`controlsTouchLive`) it only observes, so a scrub is untouched and a press restarts the hide timer (a held press
                    // does not extend it); hidden, a press is swallowed and summons nothing (the lower stage zone is a
                    // later sibling above it and takes the touch, so a drag begun here is a skip and a tap summons).
                    // While fading IN, the zone has already retracted to the seekbar's
                    // top less its ring and the whole control block (this seekbar, its labels, the spacer under it and the row)
                    // swallows until touch-live: a touch on it does nothing; while fading OUT the zone is back. On the way OUT of
                    // LUMINOUS it is dead until half drawn (`seekbarExitLive`), swallowed likewise. Attached ONLY while
                    // `luminousFading` (the fade or LUMINOUS is live; the chrome fade's own pattern, laws_compendium ui.U2, INV-RT-7).
                    // The alpha is `min(1, controlsAlpha + 1 - progress)`: 1 at rest, the controls' fade once LUMINOUS has arrived, and
                    // flat at 1 while both tweens rise together on a summoned entry (a plain lerp would pulse to about 0.75 there).
                    // NORMAL, COLLAPSED and the embedded pane carry the modifier nodes they carried before the stage.
                    .then(
                        if (luminousFading) {
                            Modifier
                                .graphicsLayer { alpha = minOf(1f, controlsAlpha + 1f - luminousProgress) }
                                .then(
                                    if (!luminous) {
                                        // On the way out: dead until it is half drawn (a press is swallowed and does not summon).
                                        if (seekbarExitLive) Modifier else Modifier.swallowPresses()
                                    } else if (controlsTouchLive) {
                                        Modifier.summonOnDown(controls)
                                    } else {
                                        Modifier.swallowPresses()
                                    },
                                )
                                .semantics { if (if (luminous) !controlsTouchLive else !seekbarExitLive) disabled() }
                        } else {
                            Modifier
                        },
                    ),
                onSeekMs = {
                    // The exact target in ms, stamped before the seek is sent.
                    seekDisplay.stampSeekTargetMs(it)
                    viewModel.seekToMs(it)
                    if (networkRangeUnsupported) networkSeekSettling = true
                },
                seekEnabled = seekEnabled,
                scopeLabel = queueScopeLabel,
                // "Show while up": the timestamps show while the controls are summoned, on the same 300 ms curve as
                // the controls' own fade. `controlsVisible` (not `controlsShown`) so that the fade OUT starts with the
                // controls' fade rather than after it. Off LUMINOUS it is `embeddedAwareCollapsed` exactly.
                isCollapsed = embeddedAwareCollapsed && !controlsVisible,
                hasCoherenceGateZero = hasCoherenceGateZero,
                onScrubStateChanged = { dragging, direction ->
                    isScrubbing = dragging
                    scrubDirection = direction
                    luminousSignals.scrubbing = dragging   // the stage's seek gestures read the cog's own signals
                    luminousSignals.scrubDir = direction
                    controls.onScrubChanged(dragging)   // a hold for the LUMINOUS controls' timer, never a summon
                },
                onTapSeek = { dir ->
                    tapSeekTrigger = dir to (tapSeekTrigger.second + 1)
                    luminousSignals.tapSeekDir = dir
                    luminousSignals.tapSeekCount = tapSeekTrigger.second
                    // A tap-seek while the controls are summoned is a touch on them, so the 4 s timer restarts.
                    if (luminous && controls.up) controls.summon()
                },
                // A timestamp tap likewise (the right-hand toggle of remaining and total); off LUMINOUS nothing runs.
                onTimestampToggle = { if (luminous && controls.up) controls.summon() },
                coverColours = seekCoverColours,
                threadLight = luminousLight,
                threadBlend = { luminousProgress },
                // The scope label yields to the chevron under the seek bar while it shows (it is drawn only in COLLAPSED
                // and LUMINOUS, never in the embedded pane): the label's alpha is scaled by what the chevron leaves.
                scopeLabelAlphaFactor = { if (!embedded && isCollapsed) 1f - chevronAlpha() else 1f })

            // Collapse zone: spacer + TransportControls + spacer fade out together.
            // graphicsLayer keeps TransportControls in composition so cog animation
            // (angle, velocity, spark state) continues tracking even when invisible.
            // Gated on `embeddedAwareCollapsed`, not the raw
            // shared `isCollapsed` flag: the embedded Library pane must never inherit
            // a standalone-instance collapse (see
            // `embeddedAwareCollapsed`'s declaration, ~:942) — an alpha-0 /
            // pointer-consuming / semantics-disabled Box with no in-pane recovery
            // affordance is an unrecoverable trap in embedded.
            //
            // THE WRAPPER BOX. `Box { swallowBox; if (verse) Verse() }`
            // replaces the bare swallow Box. **Geometric Canon Amendment IV INV-RT-4 is amended BY NAME here,
            // transcribed in Geometric Canon Amendment VII (the vacated-zone host): one added UNCONDITIONAL layout Box; every
            // gesture handler stays attached to its original node; the screen is pixel-, semantics-
            // and gesture-identical off the verse (INV-IV-4a), and the embedded pane is byte-identical
            // (INV-RT-7; witnessed by NowPlayingCollapsedZoneBaselineTest).** The wrapper is
            // unconditional because a conditional one would dispose TransportControls' cog state
            // whenever the verse toggled. The verse is a LATER SIBLING of the swallow Box, never its
            // child: the swallow consumes at the Initial pass, parent first, so a child would receive
            // only consumed events and be dead; a later sibling is hit-tested first. The wrapper adds
            // no semantics and no handler of its own; its one modifier, `fillMaxWidth()`, is a layout
            // constraint identical to the swallow Box's own.
            //
            // In LUMINOUS the summoned controls ARE
            // this transport (the bespoke row is retired). LOOK, while `controlsShown`: (a) the wrapper's alpha is the
            // controls' 300 ms fade (`maxOf(transportAlpha, controlsAlpha)`; `controlsAlpha` is 0 at rest outside LUMINOUS,
            // so NORMAL, COLLAPSED and the embedded pane keep `transportAlpha` alone); (b) the Box is raised over the verse
            // band (`zIndex`), so the transport draws over the lyric text; (c) the
            // cog's `isCollapsed` is false (below). TOUCH, while `controlsTouchLive`: (d) the pointer swallow and the
            // `disabled()` semantics are lifted, so the transport is tappable and reads as enabled; (e) a non-consuming
            // observer at the Initial pass summons the controls on any press in the zone, so a touch on a control resets
            // the 4 s hide timer without forking any transport handler.
            // The hidden phases: the lower stage
            // zone (a later sibling of the Column, at the chevron's host level, below) lies over the hidden row, so the row and
            // the seekbar beneath it receive nothing, except the part of the row under the verse host while that host composes,
            // where the zone stops at the host's top and the row's swallow consumes what the host leaves; a press on the hidden
            // or fading row does not summon on press; a TAP on the zone does.
            // HIT BEHAVIOUR by phase (the raised Box covers the WHOLE verse band):
            //   hidden (alpha 0): under the band, swallowing, disabled, as in COLLAPSED. The zone above takes the touch except
            //     under the verse host: there the band takes its own touches (a swipe or tap on it is no stage gesture).
            //   fade in, below half: raised, SWALLOWING, disabled: the zone has ALREADY retracted to the seekbar's top less its ring (the
            //     controls are summoned), so the control block (the seekbar, its labels, the spacer under it and the row) and the
            //     band beneath are both inert and a touch on the block does nothing.
            //   up (half or more, summoned): raised, observing: transport buttons fire; the band is covered (scroll and
            //     touch included) while the row is up. The zone then ends at the seekbar's top less its widened ring: the
            //     control block keeps its own touches.
            //   fade out (from the moment the controls start to hide): raised, SWALLOWING, disabled: the fading row never
            //     fires a button; the zone is back over the row, so a tap on it summons the controls (a tap, not a
            //     press) and a swipe on it skips; the band is inert until the row is gone.
            // The swallow consumes at the Initial pass, parent first, so the row's clickable children receive only
            // consumed events and stay dead in every phase but "up".
            Box(
                modifier = contentMargin
                    .fillMaxWidth()
                    .then(transportDescend)
                    .onGloballyPositioned {
                        // This wrapper holds the
                        // transport and the verse band, so its top bounds the CONTROL/LYRICS area; the seekbar fades with the
                        // controls and bounds nothing. The water's live floor, live through the descent. The
                        // Emblem's floor, the same top at FULL descent (the live descents out, the full ones in: constant through
                        // the glide, so stable). It moves only if the wrapper's height does (the sleep timer's row, a taller band).
                        val liveTop = it.positionInRoot().y
                        if (luminousLight != null) {
                            luminousLight.controlsRootTop = liveTop
                            luminousLight.controlsRestTop =
                                (liveTop - transportDescentNowPx() + transportDescentFullPx).roundToInt().toFloat()
                        }
                    },
            ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (controlsShown) Modifier.zIndex(1f) else Modifier)
                    .graphicsLayer { alpha = maxOf(transportAlpha, controlsAlpha) }
                    .then(
                        if (controlsTouchLive) {
                            // Observe only: never consumes, so every transport handler below receives the press as ever.
                            Modifier.summonOnDown(controls)
                        } else if (embeddedAwareCollapsed) {
                            // Hidden in LUMINOUS the swallow still consumes (the buttons stay dead) and summons nothing (the
                            // lower stage zone above takes the tap).
                            Modifier.swallowPresses()
                        } else Modifier
                    )
                    .semantics { if (embeddedAwareCollapsed && !controlsTouchLive) disabled() }
            ) {
                Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    // voxDims.spacerXs: seekbar and transport controls are the same functional
                    // zone (scrub → play/skip). Tight intra-zone gap (6/8/10dp C/R/L).
                    // Resolved (trimmed on tabletLandscape).
                    Spacer(
                        modifier = Modifier
                            .height(resolved.spacerXs)
                            .onGloballyPositioned { transportRowRestTopPx = (it.positionInRoot().y + it.size.height).roundToInt() - transportDescentNowPx() },   // The chevron's touch limit
                    )

                    TransportControls(isPlaying = isSessionActive && !isPaused,
                        isScrubbing = isScrubbing,
                        scrubDirection = scrubDirection,
                        tapSeekDirection = tapSeekTrigger.first,
                        tapSeekTrigger = tapSeekTrigger.second,
                        progressFraction = if (targetFrames > 0) positionFrames.toFloat() / targetFrames else 0f,
                        currentTrackKey = currentTrackKey,
                        isSessionActive = isSessionActive,
                        // While the controls are on screen in LUMINOUS the cog is NOT
                        // collapsed, so its Steady Flame and heat glow are drawn and its effects may throw sparks.
                        // `controlsShown` is 0 at rest in NORMAL, COLLAPSED and embedded, so the value there is exactly
                        // `embeddedAwareCollapsed`. It flips only while the wrapper is invisible (alpha 0 at the first
                        // frame in, 0 at the last frame of a chevron exit; a player close keeps the level, so it does not
                        // flip), and no cog effect is
                        // keyed on it, so the cog never restarts or jumps.
                        // Known limit: the cog's effects capture this flag when they launch, so a pause made
                        // while the controls are hidden throws no sparks (a pause from the visible transport does). This is
                        // therefore NOT "exactly as in the normal player" in that one case; the cog's code is untouched.
                        isCollapsed = embeddedAwareCollapsed && !controlsShown,
                        vowHeld = vowHeld,
                        sessionStarting = isSessionStarting,
                        seekSettling = networkSeekSettling,
                        streamStalled = isStreamStalled,
                        bpStreakCount = bpStreakCurrent,
                        // Kindled Cog dies under heresy — derive from live pipeline type, not a
                        // latch: the glow is allowed only when the active pipeline is NOT heretical.
                        bpStreakActive = pipelineDiag !is HereticalDiagnostics,
                        shuffleOn = queueSnapshot?.shuffleMode?.name == "ON",
                        repeatMode = queueSnapshot?.repeatMode?.name ?: "OFF",
                        transitionActivity = queueSnapshot?.transitionActivity
                            ?: TransitionActivityState.INACTIVE,
                        onPlayPause = { viewModel.togglePlayPause() },
                        // Hoisted to `skipNextViaPager` / `skipPreviousViaPager`.
                        onSkipNext = { skipNextViaPager() },
                        onSkipPrevious = { skipPreviousViaPager() },
                        onShuffleToggle = { viewModel.toggleShuffle() },
                        onRepeatToggle = { viewModel.cycleRepeatMode() })

                    // Closing Vigil countdown — MUST remain inside this graphicsLayer { alpha = transportAlpha }
                    // wrapper (except the verse band, which lives in the space
                    // the collapsed controls vacate)
                    // so it fades with TransportControls on immersive collapse. In LUMINOUS the wrapper's alpha is the
                    // summoned controls' fade, so the countdown shows with them and is tappable while they are up.
                    // Placing it outside would leave it floating over the ambient bottom-extension
                    // zone — a violation of the Ambient bottom-extension affordance doctrine
                    // (doctrine: Geometric Canon Amendment VII, the vacated-zone host — the verse band is the one named exception).
                    //
                    // **Cross-tab survival:** the timer is owned by PlaybackService (FGS-lifetime).
                    // When the user navigates away — or destroys the Activity entirely — the
                    // service-hosted timer continues running. The facade on PlaybackViewModel mirrors the live state.
                    //
                    // **Engine-vs-display clock-skew gap:** display uses wall-clock
                    // `max(0L, fireAtEpochMs - now)`; engine pause uses monotonic `delay()`.
                    // NTP wall-clock adjustments cannot affect the fire time, but may transiently
                    // desynchronize the display countdown.
                    //
                    // **Budget:** while the row shows, the budget takes its height from the cover alone (`sleepTimerActive`,
                    // the same composition state as `visible` below; `sleepTimerRowDp`: its label line between two
                    // `spacerXs` paddings, never under the 48dp `minimumInteractiveComponentSize` floor). The tier and the
                    // control scale are judged without it, so the controls are the same with and without a timer; the cover
                    // shrinks by what its slack cannot absorb and takes it back when the timer ends. Measured from this
                    // row's code, never from its layout.
                    //
                    // **Edge clearance when timer active:** the transport, this row, one more spacerXs and the outer
                    // Column's bottom padding (16dp) sit under the seek bar; the row is the extra height over the baseline.
                    val currentTimerState = sleepTimerState  // capture for smart cast
                    val timerActive = currentTimerState is SleepTimerState.Active
                    AnimatedVisibility(
                        visible = timerActive,
                        enter = fadeIn(tween(180, easing = FastOutSlowInEasing)),
                        exit = fadeOut(tween(180, easing = FastOutSlowInEasing)),
                    ) {
                        val activeState = currentTimerState as? SleepTimerState.Active
                        if (activeState != null) {
                            // The ONE countdown helper (ui/util/SleepTimerClock.kt) ticks once a second while this row is
                            // countdown helper (ui/util/SleepTimerClock.kt) ticks once a second while this row is
                            // composed; it leaves composition on Active -> Idle, and the AnimatedVisibility fades out.
                            val remainingMs = rememberSleepTimerRemainingMs(activeState.fireAtEpochMs)
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .clickable { showSleepTimerDialog = true }
                                    .padding(vertical = voxDims.spacerXs),
                            ) {
                                Text(
                                    text = formatTrackDuration(remainingMs),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WarmWhiteAccent.copy(alpha = 0.70f),
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(resolved.spacerXs))
                }
            }
            // The verse band, a later sibling bottom-anchored over the
            // vacated transport footprint. Standalone only; no feed (embedded) composes nothing.
            if (verseFeed != null && !embedded) {
                VerseOverlay(
                    feed = verseFeed,
                    embeddedAwareCollapsed = embeddedAwareCollapsed,
                    transportAlpha = { transportAlpha },
                    resolved = resolved,
                    systemReduceMotion = reduceMotion,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    // The host's top at REST (the wrapper's descent it carries taken out; added back at read by the lower stage
                    // zone), so the zone ends above the host while it composes; cleared when the host leaves composition.
                    onHostRootTopPx = { verseHostRestTopPx = if (it == null) NO_VERSE_HOST else it - transportDescentNowPx() },
                )
            }
            // There is no controls row of its own here. The summoned controls
            // are the transport above (the swallow Box, raised over this band while summoned), with its Closing Vigil
            // countdown and its Kept Vow glow, both as the transport carries them.
            } // close the verse wrapper Box
            // The Column's bounds reach the screen's bottom; this takes the same height out of the weighted pager
            // container, so the container, the art and everything above are exactly where they were. Not composed
            // when there is no reach.
            if (reachDp > 0.dp) Spacer(modifier = Modifier.height(reachDp))
        }
            // Canon Amendment VIII: the LOWER STAGE
            // ZONE, a full-width sibling at the chevron's host level carrying the one `stageGestures` modifier (it retires the
            // summon square). Its top is the pager container's bottom. Its bottom is the seekbar's measured top while the controls
            // are summoned (`controls.up`, from the first frame of the fade-in: the zone never covers a summoned control block) it
            // ends at the seekbar's top less its widened ring; else the verse host's top whenever that host composes (no cut-out
            // around the lyric toggle: the band takes no swipe and a tap on it does not summon); else the host's bottom. It is composed BEFORE the floating chevron
            // below, which is therefore hit first where they overlap (on every layout the chevron's below-seekbar
            // target lies inside this rectangle while it is summoned or fading out, so the order is load-bearing). Being a later sibling of the
            // Column, the hidden seekbar and transport beneath it receive nothing. It stays composed for the whole LUMINOUS stay
            // and ONLY its bottom edge moves, through the layout phase: no conditional modifier and no gate that flips mid-stay
            // (`controls.up`, `chevronTouchLive`, the chevron's measured condition) may touch the chain, for a zone that left composition or
            // swapped a pointer node when a summon landed would drop a pager drag in progress. From the instant the controls
            // start to hide it has its hidden extent again, so a fading row never fires a button and a tap on it goes to the
            // stage (hidden: it summons). Measured rests are
            // root pixels with the descent added at read, then taken to the host's by `chevronHostRootTopPx`. INV-RT-1: it adds
            // no size.
            // The seek Box is `scrubberHeight` tall and the framework widens its touch toward the minimum touch target only where no
            // sibling is hit directly; the zone is such a sibling, so while the controls are summoned it yields that ring.
            val scrubberPx = with(LocalDensity.current) { resolved.scrubberHeight.roundToPx() }
            val seekbarRingPx = widenedRingPx(
                scrubberPx,
                with(LocalDensity.current) { LocalViewConfiguration.current.minimumTouchTargetSize.height.roundToPx() },
            )
            if (stageGestures != null) {
                Box(
                    modifier = Modifier
                        .stageZoneInHost(
                            containerTopPx = { chevronContainerRootTopPx - chevronHostRootTopPx },
                            containerHeightPx = { chevronContainerHeightPx },
                            bottomPx = { hostHeightPx ->
                                stageZoneBottomPx(
                                    controlsSummoned = controls.up,
                                    seekbarTopPx = seekbarRestTopPx + descentNowPx() - chevronHostRootTopPx,
                                    seekbarRingPx = seekbarRingPx,
                                    verseHostTopPx = if (verseHostRestTopPx == NO_VERSE_HOST) {
                                        NO_VERSE_HOST
                                    } else {
                                        verseHostRestTopPx + transportDescentNowPx() - chevronHostRootTopPx
                                    },
                                    hostHeightPx = hostHeightPx,
                                )
                            },
                        )
                        .then(stageGestures),
                )
            }
            // The chevron is hosted HERE, at the BoxWithConstraints level, after the Column (so it still draws over the
            // pager, the banners and the corner pair), because the weighted pager container's bounds end above the target,
            // which lies below the seekbar's scrubber (an unclipped parent would not stop a touch on a child outside it,
            // only a clip would, and among overlapping siblings the hit order decides). The host layout fills the
            // BoxWithConstraints (whose bounds reach the screen's bottom) and places the 48 dp box with its top on the
            // scrubber's bottom, from two measured rests with each one's descent added back by its own lambda (the host
            // adds none). The glowing double chevron takes no layout space: the pager solves the whole canvas.
            // The 20 dp glyph is centred in the span between the scrubber's bottom and the transport row's top with
            // everything at rest (26-30 dp), at the same place on every level and every frame, so no part of it is dead
            // and it never draws over the transport row. The touch is that span on every level (it ends at the transport
            // row's top, so it never covers the verse band below the times row); it never extends above the scrubber's
            // bottom. Until the seekbar, the transport row and the container are measured it is not placed
            // (`ChevronBelowSeekbar.measured`, read in the placement phase), so it is never drawn at a dead anchor. In
            // COLLAPSED it points down and enters LUMINOUS (an open overlay closes first); in LUMINOUS the same chevron,
            // inverted, returns to COLLAPSED. The glyph exists on the immediate `isCollapsed` boolean, never in the embedded
            // pane, and its pointer node only once it is visible. In COLLAPSED the times row and its source label are
            // hidden, so nothing meets it; in LUMINOUS, while the summoned controls show the times, the scope label fades
            // out as the chevron fades in (`scopeLabelAlphaFactor`).
            if (!embedded && isCollapsed) {
                val belowSeekbar = remember(scrubberPx) {
                    ChevronBelowSeekbar(
                        topPx = { seekbarRestTopPx + descentNowPx() + scrubberPx - chevronHostRootTopPx },
                        limitPx = { transportRowRestTopPx + transportDescentNowPx() - chevronHostRootTopPx },
                        // The span under the scrubber with everything at rest, without the transport's drop: one figure
                        // on every level and every frame, so the glyph holds one place.
                        glyphSpanPx = { transportRowRestTopPx - seekbarRestTopPx - scrubberPx },
                        measured = { seekbarRestTopPx > 0 && transportRowRestTopPx > 0 && chevronContainerHeightPx > 0 },
                    )
                }
                LuminousChevron(
                    inverted = luminous,
                    interactive = chevronTouchLive,   // derived from the same value as the alpha below
                    onClick = {
                        if (luminous) {
                            viewModel.setPlayerLevel(PlayerLevel.COLLAPSED)
                        } else {
                            dismissActiveOverlay()
                            viewModel.setPlayerLevel(PlayerLevel.LUMINOUS)
                        }
                    },
                    modifier = Modifier
                        .floatBelowContentInHost(belowSeekbar)
                        .graphicsLayer { alpha = chevronAlpha() },   // it fades with the summoned controls in LUMINOUS, and cross-fades at the edges
                )
            }
            } // close CompositionLocalProvider(LocalNowPlayingBudget provides resolved)
        } // close BoxWithConstraints

        // Pipeline card overlay — press-and-hold on metadata toggles visibility
        AnimatedVisibility(
            visible = showPipeline && !queueBrowseMode,
            enter = fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                scaleIn(tween(180, easing = FastOutSlowInEasing), initialScale = 0.92f),
            exit = fadeOut(tween(120)) +
                scaleOut(tween(120), targetScale = 0.95f),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Transparent)
                    .clickable { showPipeline = false },
                contentAlignment = Alignment.Center,
            ) {
                // Safety net: bound the card to ~85% of
                // screen height so the inner verticalScroll has something to
                // scroll against on small screens / future maximum-DSP cases.
                val maxCardHeight = (LocalConfiguration.current.screenHeightDp * 0.85f).dp
                // PipelineCard dispatcher routes to HereticalPipelineCard
                // (when pipelineDiag is HereticalDiagnostics) or RenderPipelineCard (USB path).
                PipelineCard(
                    diag = pipelineDiag,
                    // USB-path params — forwarded by dispatcher when diag is PlaybackDiagnostics
                    source = staticDiag.source,
                    render = staticDiag.render,
                    device = staticDiag.device,
                    resamplerConfig = staticDiag.resamplerConfig,
                    // I13b: the heretical lane's live clip counts (null unless that lane holds the output); the
                    // USB path reads its own from the diagnostics the dispatcher is handed.
                    clipCounts = viewModel.hereticalClipCounts.collectAsStateWithLifecycle().value,
                    // Both are ViewModel projections sourced from
                    // ClassificationInputSnapshot.dynamic via
                    // PlaybackEngine.classificationInputFlow.
                    convolverRowUiState = viewModel.convolverRowUiState.collectAsStateWithLifecycle().value,
                    pipelineCardRowsState = viewModel.pipelineCardRowsState.collectAsStateWithLifecycle().value,
                    eq = staticDiag.eq,
                    // Network transcode-witness verdict,
                    // threaded from the static tier exactly like eq above. Null for local-file
                    // sessions; that nullity is the SOURCE → DECODE peek row's visibility gate.
                    networkTranscodingVerdict = staticDiag.networkTranscodingVerdict,
                    integrity = viewModel.integrityDigest.collectAsStateWithLifecycle().value,
                    // Latching gesture: explicit dismiss via the X button on
                    // the card itself (in addition to tap-outside on the
                    // overlay Box wrapper).
                    onDismiss = { showPipeline = false },
                    // Non-DSD envelope
                    // hydration source for the two-path Elvis derivation at the
                    // render seam.
                    song = viewModel.currentSong.collectAsStateWithLifecycle().value,
                    modifier = Modifier
                        .fillMaxWidth(0.82f)
                        .heightIn(max = maxCardHeight)
                        .clickable { /* consume click — don't close */ },
                )
            }
        }

        // Closing Vigil dialog — sleep timer preset picker.
        if (showSleepTimerDialog) {
            ClosingVigilDialog(
                timerState = sleepTimerState,
                onDismiss = { showSleepTimerDialog = false },
                onBeginTimer = { minutes ->
                    viewModel.setSleepTimer(minutes)
                    showSleepTimerDialog = false
                },
                onExtendTimer = { minutes ->
                    viewModel.extendSleepTimer(minutes)
                    showSleepTimerDialog = false
                },
                onCancelTimer = {
                    viewModel.cancelSleepTimer()
                    showSleepTimerDialog = false
                },
            )
        }
    }
}


/**
 * The Charta Reveal.
 *
 * A curated top-to-bottom reveal of the currently-playing track's *bibliographic* metadata
 * (title, artist, album, release year, track/disc position, duration, provenance fields) —
 * distinct from Cantor Obscura's artist/album browse and the Pipeline Card's fidelity truth
 * ([Song]'s fidelity-family fields are structurally excluded; genre/composer are
 * structurally excluded as well).
 *
 * **Own render surface, not a Cantor mode.** This composable does not read or mutate
 * [CantorDissolution]'s state — it drives blur/scrim/reveal off its **own** progress float,
 * constructed via its own [Transition]. It reuses the [blurredAlphaLayer] *primitive*
 * ([AmbientStyleBlur.kt]) directly, the same primitive [CantorDissolution] consumes, but
 * shares no mutable animation state with it.
 *
 * **Render topology (forbidden-path avoidance):**
 * - Blur: a single `Image` copy of the album art wrapped in [blurredAlphaLayer] at a
 *   FIXED radius (own `maxBlurDp`) — only its alpha rises with progress. No animated
 *   blur radius; inherits [blurredAlphaLayer]'s `>= 0.5f` sub-pixel guard by construction
 *   (radius is fixed and non-zero whenever the layer is composed).
 * - Scrim: `Modifier.background(Brush.verticalGradient(...))` with stop offsets that animate
 *   downward with progress — draw-time paint, no RenderNode, no `graphicsLayer`. Precedent:
 *   `PrismaticAmbient`'s animated `Brush.verticalGradient` background (AmbientStyleBlur.kt).
 * - Text: `Modifier.drawWithContent { clipRect(bottom = progress * height) { drawContent() } }`
 *   — hardware scissor, no RenderNode, no `graphicsLayer` clip. Precedent: `ambientTopFence()`
 *   (AmbientBackground.kt).
 * - FORBIDDEN and NOT used here: `BlendMode.DstIn` masking, any offscreen compositing layer
 *   wrapped around the blurred layer, or `graphicsLayer { renderEffect / blendMode }` for the
 *   reveal itself (the Adreno `vkBeginCommandBuffer` RenderEffect-stacking crash class).
 *
 * **Cantor vignette stays inert:** the tile's
 * `AlbumArtVignette` is gated only on `cantorProgress`/`rackFocusMiddleAlpha` and is not
 * touched here — the Charta carries its own scrim.
 *
 * **reduceMotion:** collapses the reveal to an instant `snap()` — no travel.
 *
 * **Content:** curated bibliographic fields from [song] only. Null/absent fields
 * are omitted, never fabricated — a tagless source renders a bare Charta.
 *
 * @param open Drives the reveal transition; mirrors [CantorDissolution]'s `visible` contract
 *   (conditional composition at rest-closed so pointer events pass through to the tile below).
 * @param song The currently-playing track's full [Song] record, or null when no track is
 *   loaded / not yet resolved from the snapshot.
 * @param reduceMotion Caller-supplied `TRANSITION_ANIMATION_SCALE == 0f` signal — the same
 *   read [NowPlayingScreen] and [CantorDissolution] each perform independently (registry.H4-rm).
 * @param modifier Applied to the outermost clipped [BoxWithConstraints]. Callers mirror
 *   [TrackArtworkCard] / [CantorDissolution]'s modifier exactly (sibling-modifier-mirror
 *   posture) so the reveal shares the tile's exact bounds and rounded-corner clip.
 */
@Composable
private fun ChartaReveal(
    open: Boolean,
    song: Song?,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    // Nullable, default-null second
    // carrier parameter — mirrors the assayResult/assaySampleRateHz/
    // assayProgressFlow pattern below: keeps existing callers + Compose
    // previews byte-unchanged (Charta-scoped exposure; never a Song field).
    provenance: com.voxmachinaaudio.player.data.db.ChartaProvenance? = null,
    // Nullable, default-null — same "keeps existing callers/previews byte-unchanged"
    // posture as `provenance` above. Rendered ONLY when non-null AND its own
    // `normalizationSource == LOUDNESS` (the Charta never shows dead state —
    // see MeasuredSourceProvenanceRow's own row-suppression note).
    measuredSourceProvenance: com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance? = null,
    // Nullable, default-null — same "keeps existing
    // callers/previews byte-unchanged" posture as [provenance] /
    // [measuredSourceProvenance] above. Rendered ONLY when the
    // id-guard (resolveVersoDisplayPath) accepts it AND a non-blank
    // back-art path is present.
    versoCarrier: com.voxmachinaaudio.player.data.db.VersoCarrier? = null,
    // Nullable; null keeps the Charta
    // byte-for-byte its original shape (bibliographic papers only, no assay
    // sections) for callers/previews that don't thread the assay flow yet.
    assayResult: com.voxmachinaaudio.player.audio.assay.AssayResult? = null,
    assaySampleRateHz: Int? = null,
    // Nullable StateFlow, not a
    // pre-collected value — collected at the narrowest scope in
    // AssayLoadingProgress below, not here. Null keeps existing
    // callers (previews etc.) byte-unchanged: no collection, no bar, cog-only
    // fallback via AssayReveal's own `progress = null` default.
    assayProgressFlow: kotlinx.coroutines.flow.StateFlow<Float?>? = null,
) {
    // Own Transition<Boolean> — never shares CantorDissolution's cantorProgress.
    // Same shape as CantorDissolution's own updateTransition usage,
    // deliberately NOT the same instance.
    val transition = androidx.compose.animation.core.updateTransition(
        targetState = open,
        label = "chartaReveal",
    )
    val progress by transition.animateFloat(
        transitionSpec = {
            if (reduceMotion) snap() else tween(durationMillis = 450, easing = EaseInOutCubic)
        },
        label = "chartaProgress",
    ) { isOpen -> if (isOpen) 1f else 0f }

    // Outer composition guard — mirrors CantorDissolution's `if (transition.targetState ||
    // progress > 0f)` exactly: at rest-closed the Box is removed from composition so pointer
    // events pass through to the artwork/queue/pipeline gesture surfaces beneath it.
    if (transition.targetState || progress > 0f) {
        BoxWithConstraints(
            // Clip + auramiteBorderArtwork(alpha) mirrors CantorObscuraPanel.kt:419-422's
            // exact clip-then-border pairing — literal Cantor parity. alpha = progress (the
            // same reveal-progress value already driving the clip-wipe + verticalScrollbar
            // fade) so the border fades in/out coincident with the reveal/exit — no pop at
            // completion, no static border sitting over the un-revealed region.
            modifier = modifier
                .clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp))
                .auramiteBorderArtwork(alpha = progress),
        ) {
            val density = LocalDensity.current
            val voxDims = LocalVoxDimensions.current

            // Own fixed maxBlurDp — visually matched to Cantor's rest/peak feel but
            // computed independently; CantorDissolution's maxBlurDp is private to its own
            // BoxWithConstraints (CantorDissolution.kt) and not reachable from here without
            // a shared extraction.
            val panelMinDimen = minOf(maxWidth, maxHeight)
            val maxBlurDp = (panelMinDimen.value * 0.065f).coerceIn(8f, 48f).dp
            val maxBlurPx = with(density) { maxBlurDp.toPx() }

            // ── Layer 1: blurred album-art copy — FIXED radius, alpha rises with progress ──
            // (I10/I11: fixed radius means blurredAlphaLayer's own >=0.5f guard is satisfied
            // unconditionally whenever this layer composes; only alpha animates.)
            val artworkUri = song?.albumArtUri
            if (artworkUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val context = LocalContext.current
                val artworkRequest = remember(artworkUri) {
                    ImageRequest.Builder(context).data(artworkUri).allowHardware(false).build()
                }
                val chartaArtPainter = rememberAsyncImagePainter(model = artworkRequest)
                Image(
                    painter = chartaArtPainter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blurredAlphaLayer(blurRadiusPx = maxBlurPx, alpha = progress),
                )
            }

            // ── Layer 2: sweep scrim — Brush.verticalGradient, stops animate downward ──
            // Draw-time paint (background), no graphicsLayer, no RenderNode. MatteBlack-family,
            // dark enough to carry the tag-column text legibly over any album art.
            // At progress=0: fully transparent gradient (all stops alpha=0) — no visible scrim.
            // At progress=1: scrim has swept fully down, dark from top to bottom.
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

            // ── Layer 3: bibliographic tag column — draw-phase clipRect reveal ──
            // Modifier.drawWithContent { clipRect(bottom = progress * height) { drawContent() } }
            // — hardware scissor clip, NOT graphicsLayer clip. Unblurred, unmasked Text/Column.
            // verticalScroll floor: on Compact-Short at large fontScale a fully-tagged track can exceed
            // the square tile; Arrangement.Bottom would then spill the MOST important rows (title/artist)
            // off the TOP edge and hard-clip them silently. rememberScrollState + verticalScroll makes the
            // overflow reachable rather than lost. When content fits (the common case) the column still
            // bottom-anchors; when it overflows, it scrolls from the top so title/artist are reachable.
            val chartaScroll = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // No scroll indicator: the reveal simply scrolls when a fully-tagged track
                    // overflows the tile; the reader is trusted to scroll, unaided. The scroll
                    // itself (`.verticalScroll`) stays so every tag remains reachable.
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
                verticalArrangement = Arrangement.Bottom,
            ) {
                ChartaTagColumn(song = song, provenance = provenance, reduceMotion = reduceMotion)
                // Sibling call to ChartaTagColumn, not nested inside it —
                // MeasuredSourceProvenance is not a Song/ChartaProvenance
                // field and carries its own id-guard (song may be non-null
                // here while measuredSourceProvenance still lags one frame
                // behind on a fast track-skip, same async-carrier class as
                // chartaProvenance above).
                MeasuredSourceProvenanceRow(
                    provenance = measuredSourceProvenance,
                    currentSongId = song?.id,
                    reduceMotion = reduceMotion,
                )
                // Sibling call, placed after the metadata reveal (ChartaTagColumn +
                // MeasuredSourceProvenanceRow above), before the Assay reveal below. The id
                // guard lives inside VersoPanel itself (resolveVersoDisplayPath) — no node at
                // all when absent/stale.
                com.voxmachinaaudio.player.ui.components.VersoPanel(
                    carrier = versoCarrier,
                    currentSongId = song?.id,
                )
                // The assay sections
                // append below the bibliographic papers, WITHIN this same
                // scrollable Column (coexists, not a separate
                // affordance). Auto-fires on summon via triggerAssay() at
                // the openOverlay(CHARTA) call site; this composable only
                // collects+renders the resulting state.
                //
                // Network branch: the assay is the Charta's ONE stated absence
                // for a streamed track. triggerAssay() walls off id 0L (see
                // assayEligibleForCharta in PlaybackViewModel), so composing
                // the loading sigil here would spin forever over a decode
                // that will never start — render the honest line instead.
                // song.id == 0L is the same network sentinel discriminator
                // deriveNetworkChartaSong keys on.
                if (song != null && song.id == 0L) {
                    // Symmetric spacerSm padding matches the AssayLoadingProgress slot
                    // this branch structurally replaces:
                    // the Charta's bottom rhythm must not shift on track
                    // source alone. No maxLines — deliberately: this is wrapping
                    // prose, not a single-line data row like its ChartaTagColumn
                    // siblings; it wraps inside the scrollable Column.
                    Text(
                        text = NETWORK_ASSAY_ABSENCE_LINE,
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                        modifier = Modifier.padding(vertical = voxDims.spacerSm),
                    )
                } else {
                    AssayLoadingProgress(
                        result = assayResult,
                        sampleRateHz = assaySampleRateHz,
                        progressFlow = assayProgressFlow,
                    )
                }
            }
        }
    }
}

/**
 * Thin wrapper around `com.voxmachinaaudio.player.ui.components.AssayReveal`
 * whose sole purpose is to be the collection point for [progressFlow] — a
 * **separately-invoked composable function**, so the `State` read via
 * `collectAsStateWithLifecycle` below restarts only *this* function's own
 * recomposition scope, not [ChartaReveal]'s (which would otherwise re-run its
 * entire blur/scrim/tag-column body on every one of the ~180-235 progress
 * emissions over a 15-20s decode). [ChartaTagColumn] is [ChartaReveal]'s sibling
 * call, invoked once above this wrapper — it is never re-invoked by this
 * composable's own recomposition.
 *
 * **Precision note: the bounded blast radius is THIS function
 * plus the `AssayReveal` call below, not merely this function alone.** Because
 * `progress` is passed as a plain parameter into `AssayReveal` (not collected
 * a second time inside it), every progress emission that restarts this
 * function's scope also re-invokes `AssayReveal` in full — including
 * `AssayReveal`'s own top-level `Column` and its pre-seal loading branch (see
 * that function's KDoc). What is genuinely spared is everything OUTSIDE this
 * call: [ChartaReveal]'s blur/scrim layers and its [ChartaTagColumn] sibling
 * call, which live in [ChartaReveal]'s own composable scope and are never
 * re-invoked by this wrapper's recomposition. `AssayReveal`'s sealed-row
 * rendering is separately safe because it sits behind an early `return` in the
 * pre-seal branch and is never composed at all while loading — a "never
 * composed" guarantee, not a "recomposition scope excludes it" one.
 *
 * [progressFlow] is null for callers that pass no flow (previews, etc.) — no
 * collection occurs, `progress` stays null, and `AssayReveal`/`CogitatingSigil`
 * fall back to the indeterminate cog-only rendering unchanged.
 */
@Composable
private fun AssayLoadingProgress(
    result: com.voxmachinaaudio.player.audio.assay.AssayResult?,
    sampleRateHz: Int?,
    progressFlow: kotlinx.coroutines.flow.StateFlow<Float?>?,
) {
    val progress = progressFlow?.let {
        it.collectAsStateWithLifecycle().value
    }
    com.voxmachinaaudio.player.ui.components.AssayReveal(
        result = result,
        sampleRateHz = sampleRateHz,
        progress = progress,
    )
}

/**
 * Curated bibliographic tag rows. Renders: title, artist, effectiveAlbumArtist() (when it differs from
 * artist — no redundant duplicate row), album, releaseYear, track/disc position, formatted
 * duration, and the six pressing-provenance rows (Source Medium, Edition, Cat. No.,
 * Label, Composer, Barcode) via [provenance], then fileName, folderPath, fileSize. Absent
 * (null/blank) fields are omitted outright — never fabricated, never rendered as placeholder
 * text that could read as data.
 *
 * Deliberately excluded, by construction: bitDepth, sampleRate, isDsd, mimeType,
 * containerFormat, compressionType (the Pipeline Card is the sole source of fidelity truth).
 *
 * **Pressing provenance:** [provenance] is the
 * Charta-scoped carrier — NEVER a [Song] field (preserves the library-hygiene
 * guarantee). Every provenance row is a *declared* tag; Source Medium carries an explicit
 * "(declared)" qualifier so its epistemic status reads plainly beside the Assay's *measured*
 * rows (declared, never measured; no verdict is rendered). A row renders only
 * when [provenance] is non-null, its `id` matches [song]'s id, AND the specific field is
 * present and non-blank (honest absence, charter.§I.1).
 *
 * **Synchronous id-guard.** [provenance] is produced by an
 * async `produceState` at the call site that is NOT the same asynchrony class as [song]'s
 * synchronous derivation — across a rapid track-skip, the carrier can retain the PREVIOUS
 * track's provenance for one or more frames after [song] has already advanced to the new
 * track. This function guards against that by comparing `provenance.id` to `song.id` at
 * render time: a mismatch prunes ALL four rows to honest-absence for that frame, so no
 * frame ever renders one track's provenance beside a different track's title.
 */
/**
 * Render-time id-guard. Returns the
 * carrier ONLY when it belongs to the currently-displayed track; a stale carrier
 * (id mismatch, during the produceState async-read gap after a track-skip) yields
 * null so ChartaTagColumn prunes all four rows to honest absence (charter.§I.1) rather
 * than rendering a different track's provenance beside the current title.
 * Extracted as a pure function so the mismatched-id branch is unit-testable without
 * the (project-wide broken) Compose createComposeRule harness.
 */
internal fun prunedChartaProvenance(
    provenance: com.voxmachinaaudio.player.data.db.ChartaProvenance?,
    songId: Long,
): com.voxmachinaaudio.player.data.db.ChartaProvenance? =
    provenance?.takeIf { it.id == songId }

/**
 * The dismiss predicate. The Charta dismisses iff it is currently
 * open AND the now-playing track IDENTITY actually changed. A same-track seek leaves
 * the key unchanged, so it does not dismiss; an already-closed Charta is a no-op.
 * Extracted pure for unit-testability (see ChartaDismissGuardTest's KDoc for the harness
 * state-of-truth) — mirrors prunedChartaProvenance and the Cantor's decideCantorAlbumReanchor.
 *
 * **Identity key = [OneFilePlaybackRequest.trackKey] (uriString), not the numeric id**.
 * Every network track shares the sentinel id `0L`
 * (NetworkExtensions.toPlaybackRequest), so an id-keyed predicate could not see a
 * network→network track advance and the Charta — a per-track document — would sit open
 * across it. For library tracks the two keys are equivalent (distinct id ⇔ distinct uri),
 * so this is a pure widening, not a behavior change on the local path.
 */
internal fun shouldDismissCharta(
    currentTrackKey: String?,
    previousTrackKey: String?,
    chartaOpen: Boolean,
): Boolean = chartaOpen && currentTrackKey != previousTrackKey

/**
 * Network-track Charta derivation. The Charta shows the track's metadata; only the
 * measurement/decode is absent.
 *
 * A network track has no library [Song] row (sentinel id `0L`), so the Charta's
 * usual `allSongsSnapshot` lookup yields null and the document rendered bare. This
 * derivation builds the Charta's display carrier from what the engine ALREADY
 * witnesses for the stream.
 *
 * **Lane-discriminated precedence.** The precedence order depends on [isNativeLane]:
 *
 *  - **Native lane (Subsonic/Jellyfin/Plex — [isNativeLane] true):**
 *    1. **Directory (API) truth** ([OneFilePlaybackRequest.displayName]/`artist`/
 *       `album`, set from the server's own catalog directory listing at browse
 *       time — the same evidence the three-witness store's shadow tuple is
 *       stamped from). Preferred: the API directory is the
 *       server's declared truth.
 *    2. **Stream tags** ([com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.streamTags]):
 *       fallback per FIELD when the directory carries no value for it (a
 *       server whose catalog omits `album`, say). A divergence between the two
 *       — both present, disagreeing — resolves in this order (directory
 *       wins) rather than the field silently blending; no contradiction UI is shown.
 *  - **DLNA lane ([isNativeLane] false) — BYTE-UNCHANGED.** Stream
 *    tags remain preferred, DIDL fields the fallback,
 *    because [Advertised.SourceFile] never backs a DLNA track, so there is no
 *    native-only flip to gate in this lane.
 *
 * **[isNativeLane] discriminator — boundary reuse, no new field.**
 * [OneFilePlaybackRequest.scrobbleMetadata]`?.nativeSongId` is
 * ALREADY gated non-null iff the track's own [com.voxmachinaaudio.player.network.library.Advertised]
 * variant is [com.voxmachinaaudio.player.network.library.Advertised.SourceFile]
 * — the identical native-lane marker [com.voxmachinaaudio.player.network.library.scrobbleMetadataForTrack]
 * gates `nativeSongId`/`sourceServerId`/`mbid` on (`NetworkExtensions.kt`).
 * Reusing it here avoids adding a parallel lane flag to [OneFilePlaybackRequest]
 * (which cannot hold an [com.voxmachinaaudio.player.network.library.Advertised]-typed
 * field without a `network.library` dependency `engine.workflow` does not have).
 * **Named edge case:** a native-lane track whose directory listing lacks
 * EITHER artist or title (not necessarily both — [ScrobbleMetadata.fromDidl]'s
 * own admission gate is `trimmedArtist.isEmpty() || trimmedTitle.isEmpty()`)
 * maps to a null [OneFilePlaybackRequest.scrobbleMetadata] and is therefore treated
 * as non-native here — it falls to the DLNA-shaped (stream-tags-preferred)
 * branch. This is the safe direction: there is no directory text to prefer in
 * that case regardless, so the fallback never actually diverges from what the directory-first order
 * would have produced.
 *
 * **Session-coherence guard:** [source] is the
 * engine's diag snapshot and advances a session-open later than the queue snapshot
 * under a rapid skip. Stream tags are consumed ONLY when [diagTrackUri] (the
 * StaticDiagnostics track-identity anchor, emitted atomically with [source]) equals
 * the current track's uriString — a mismatched frame degrades to directory/DIDL-only
 * honestly rather than rendering the PREVIOUS stream's tags beside the new track's
 * name.
 *
 * The synthetic [Song] is a display carrier for [ChartaTagColumn] ONLY — it keeps
 * the network sentinel `id = 0L` (the discriminator [ChartaReveal] uses for the
 * assay-absence line) and leaves every library-apparatus field at its absent
 * default (blank fileName/folderPath, null fileSize/track/disc), so those rows
 * OMIT — the sole absence *statement* belongs to the assay.
 *
 * Returns null for a null/non-network current track (library tracks resolve via
 * the snapshot lookup as before).
 */
internal fun deriveNetworkChartaSong(
    currentTrack: OneFilePlaybackRequest?,
    source: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata?,
    diagTrackUri: String?,
): Song? {
    if (currentTrack == null || currentTrack.id != 0L) return null
    val uri = currentTrack.uriString
    val isHttp = uri.startsWith("http://", ignoreCase = true) ||
        uri.startsWith("https://", ignoreCase = true)
    if (!isHttp) return null
    val tags = if (diagTrackUri == uri) source?.streamTags else null
    val coherentSource = if (diagTrackUri == uri) source else null
    // L28 — see this function's own KDoc "isNativeLane discriminator" paragraph.
    val isNativeLane = currentTrack.scrobbleMetadata?.nativeSongId != null
    val title: String
    val artist: String
    val album: String
    if (isNativeLane) {
        title = currentTrack.displayName.takeIf { it.isNotBlank() } ?: tags?.title ?: currentTrack.displayName
        artist = currentTrack.artist?.takeIf { it.isNotBlank() } ?: tags?.artist.orEmpty()
        album = currentTrack.album?.takeIf { it.isNotBlank() } ?: tags?.album.orEmpty()
    } else {
        title = tags?.title ?: currentTrack.displayName
        artist = tags?.artist ?: currentTrack.artist.orEmpty()
        album = tags?.album ?: currentTrack.album.orEmpty()
    }
    return Song(
        id = 0L,
        title = title,
        artist = artist,
        album = album,
        albumId = 0L,
        durationMs = coherentSource?.durationMs ?: currentTrack.durationMs ?: 0L,
        uri = uri,
        albumArtUri = currentTrack.albumArtUri,
        folderPath = "",
        dateAdded = 0L,
        releaseYear = tags?.year,
    )
}

/**
 * The Charta's honest assay-absence line for network streams.
 * The measurement/decode is the ONE absence the
 * Charta states outright (every other missing datum simply omits its row). The
 * assay measures the whole file; over a stream that would mean decoding the entire
 * file across the connection, so it is not performed. "Assay"
 * is internal vocabulary barred from glass (the standing
 * boundary at LoudnessAcquisitionStatus — never "governor"/"thermal ceiling"/
 * "assay"/"worker" in listener copy); the line speaks of "signal measurement",
 * the listener-facing sense of what is withheld.
 */
internal const val NETWORK_ASSAY_ABSENCE_LINE =
    "Signal measurement is not performed for network streams — it would " +
        "require decoding the entire file over the connection."

@Composable
internal fun ChartaTagColumn(
    song: Song?,
    provenance: com.voxmachinaaudio.player.data.db.ChartaProvenance? = null,
    reduceMotion: Boolean = false,
) {
    if (song == null) {
        // No track resolved yet — bare Charta, no fabricated content (I12).
        return
    }
    val voxDims = LocalVoxDimensions.current
    // Synchronous id-guard. `song` is guaranteed
    // non-null here (early return above). Pruning on an id mismatch is what
    // converts the produceState carrier's async-lag window into honest
    // absence instead of a stale-track frame: see this function's KDoc and
    // the produceState call-site comment above for the full race analysis.
    // Extracted to prunedChartaProvenance —
    // same `takeIf { it.id == songId }` expression, unit-tested in
    // ChartaProvenanceGuardTest.
    val prov = prunedChartaProvenance(provenance, song.id)

    if (song.title.isNotBlank()) {
        Text(
            text = song.title,
            style = MaterialTheme.typography.titleLarge,
            color = SoftWhite,
            maxLines = 2,
        )
    }
    if (song.artist.isNotBlank()) {
        Text(
            text = song.artist,
            style = MaterialTheme.typography.bodyMedium,
            color = DimWhite,
            maxLines = 1,
        )
    }
    val albumArtist = song.effectiveAlbumArtist()
    if (albumArtist.isNotBlank() && !albumArtist.equals(song.artist, ignoreCase = true)) {
        Text(
            text = "Album Artist: $albumArtist",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
        )
    }
    if (song.album.isNotBlank()) {
        val albumLine = if (song.releaseYear != null) "${song.album} (${song.releaseYear})" else song.album
        Text(
            text = albumLine,
            style = MaterialTheme.typography.bodyMedium,
            color = DimWhite,
            maxLines = 1,
        )
    }
    val position = when {
        song.discNumber != null && song.trackNumber != null ->
            "Disc ${song.discNumber}, Track ${song.trackNumber}"
        song.trackNumber != null -> "Track ${song.trackNumber}"
        else -> null
    }
    if (position != null) {
        Text(
            text = position,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
        )
    }
    if (song.durationMs > 0L) {
        Text(
            text = formatTrackDuration(song.durationMs),
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
        )
    }
    // The declared-tag rows come from ONE pure list, [chartaTagRows], read by this Charta and by the share-witness card,
    // so the two show the same data. Every row keeps its guards: `prov` is the id-guarded
    // carrier (`prunedChartaProvenance` above), a blank or absent tag yields no row, Source Medium
    // carries "(declared)", no verdict is derived, recordLabel never enters the identity path,
    // and the barcode is never a QR. The row text is `"$label: $value"`.
    //
    // Long-value affordance: each value can run long (full composer
    // name, remaster-edition string, catalogue number), so the row scrolls via an always-on intra-cell
    // `basicMarquee` that only animates when the content actually exceeds the row width; under reduce-motion it
    // yields to the static `Ellipsis` fallback. This is the same explicit-gate marquee as registry.L2's
    // Pipeline / metadata intra-cell marquee sub-case, here on a lone row — `fillMaxWidth` (NOT `weight(1f)`), because each row is a lone Column child with no sibling to share space
    // with; reduce-motion yield = registry.L3. Not gated by the LazyList marquee debounce (registry.T2b) — these
    // rows are in a plain verticalScroll Column and are non-interactive.
    //
    // Grouping: the pressing rows stand unlabelled; "Recording" and "Credits" are labelled
    // when the group holds a row. A barcode whose digits dispatch to a supported 1D symbology (EAN-13/UPC-A/EAN-8)
    // AND pass the writer's checksum draws as a scannable glyph (PressingBarcodeGlyph, white chip flush with the
    // ledger rail); anything else degrades to the plain "Barcode: <raw>" text row.
    val marquee = Modifier
        .fillMaxWidth()
        .then(if (reduceMotion) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE))
    var lastTagGroup: ChartaTagGroup? = null
    chartaTagRows(prov).forEach { row ->
        if (row.group != lastTagGroup) {
            lastTagGroup = row.group
            if (row.group != ChartaTagGroup.RELEASE) {
                ChartaSectionLabel(row.group.title)
            }
        }
        val isGlyph = row.label == CHARTA_BARCODE_LABEL &&
            dispatchBarcodeSymbology(row.value) is BarcodeSymbologyDispatch.Renderable
        if (isGlyph) {
            PressingBarcodeGlyph(rawBarcode = row.value, modifier = Modifier.fillMaxWidth())
        } else {
            Text(
                text = "${row.label}: ${row.value}",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = marquee,
            )
        }
    }
    Spacer(modifier = Modifier.height(voxDims.spacerXs))
    if (song.fileName.isNotBlank()) {
        Text(
            text = song.fileName,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
            maxLines = 1,
        )
    }
    if (song.folderPath.isNotBlank()) {
        Text(
            text = song.folderPath,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
            maxLines = 2,
        )
    }
    if (song.fileSize != null) {
        Text(
            text = formatChartaFileSize(song.fileSize),
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
            maxLines = 1,
        )
    }
}

/**
 * In-list section label. Mirrors
 * `DiscogsVerdictDetailScreen.kt`'s `FieldSectionLabel` visual idiom exactly (uppercase
 * caption, `labelSmall`, [WarmWhiteAccent] at 0.7 alpha, semi-bold, 1sp tracking,
 * `top = voxDims.spacerSm`) — deliberately NOT a full
 * [com.voxmachinaaudio.player.ui.components.VoxScreenHeader]. A private sibling rather
 * than a shared import, same posture as [AlbumChartaRows.kt]'s own `AlbumChartaSectionLabel`
 * — the two composables live in different screen modules with no existing shared "section
 * label" component (reuse the concept, not a cross-module import).
 */
@Composable
private fun ChartaSectionLabel(title: String) {
    val voxDims = LocalVoxDimensions.current
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = WarmWhiteAccent.copy(alpha = 0.7f),
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        modifier = Modifier.fillMaxWidth().padding(top = voxDims.spacerSm, bottom = voxDims.spacerXxs),
    )
}

/**
 * The Charta's loudness line. A measured track names its
 * stored integrated loudness, "Loudness: Measured at −14.2 LUFS" (true minus, root locale,
 * one decimal); the figure is the raw stored value, never an applied or clamped gain. Every
 * other tier, and a Measured tier with no stored value, keeps "Loudness: <tier>".
 */
internal fun chartaLoudnessLine(
    provenance: com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance,
): String {
    val lufs = provenance.integratedLufs
    return if (provenance.displayTier == "Measured" && lufs != null) {
        "Loudness: Measured at ${formatDb(lufs)} LUFS"
    } else {
        "Loudness: ${provenance.displayTier}"
    }
}

/**
 * The Charta's boost-limit disclosure: a called-for boost is withheld for want of a valid peak
 * measurement, or held at the track's own peak. The two causes are worded apart; all three limits are named.
 */
internal fun chartaBoostLimitLine(limit: com.voxmachinaaudio.player.engine.gain.NormalizationLimit): String = when (limit) {
    com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NO_PEAK -> "Boost withheld — no valid peak measurement"
    com.voxmachinaaudio.player.engine.gain.NormalizationLimit.PEAK_CEILING -> "Boost held at this track's own peak"
    com.voxmachinaaudio.player.engine.gain.NormalizationLimit.HARDWARE_BOUND -> "Boost held at the hardware maximum"
    com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE -> ""
}

/**
 * Measured-source provenance row.
 *
 * **Sibling of [ChartaTagColumn], not nested inside it** (call-site comment
 * above) — [MeasuredSourceProvenance] is not a [Song]/[ChartaProvenance]
 * field, and carries its own id-guard against the SAME async-carrier lag
 * [ChartaTagColumn]'s own KDoc documents for `prov` (a `produceState` DAO
 * read landing one or more dispatcher hops after a track-skip).
 *
 * **The Charta never shows dead state — no
 * row at all when [com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance.normalizationSource]
 * `!= LOUDNESS`.** A listener who has never activated Loudness Normalization
 * (or has RG active instead) sees NOTHING here — not a greyed "Off" row,
 * not a placeholder. This mirrors [ChartaTagColumn]'s own plain-absence
 * discipline for null/blank declared-tag fields, extended to "the
 * feature itself is inactive" as a form of absence.
 *
 * **Row idiom matches [ChartaTagColumn] exactly** — plain `Text` rows,
 * `bodySmall`/`labelSmall`, [DimWhite], `maxLines`, no dense data-table
 * treatment ([AssayRowStatic]'s idiom belongs to the assay section
 * specifically; this is bibliographic-Charta prose, the same register as
 * the pressing-provenance rows immediately above it).
 *
 * @param provenance The current track's measured-source snapshot, or null
 *   (not yet resolved / feature inactive / DAO unavailable — plain absence,
 *   no row).
 * @param currentSongId The currently-DISPLAYED song's id — id-guard against
 *   [provenance] lagging one or more frames behind a rapid track-skip
 *   (mirrors [prunedChartaProvenance]'s synchronous guard for `prov`). Since
 *   [MeasuredSourceProvenance] carries no `songId` field of its own (it is
 *   not keyed the way [ChartaProvenance] is), the guard here is enforced at
 *   the `produceState` carrier's OWN key (`queueSnapshot?.currentTrack?.id`)
 *   rather than a per-row field comparison — a stale carrier value is only
 *   observable for the single frame between a key change and the next
 *   `produceState` recomposition, the identical window
 *   [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.chartaProvenance]
 *   accepts for its own carrier (that carrier's field-level guard exists
 *   because [ChartaProvenance] persists an `id` to compare against; this
 *   type does not, so [currentSongId] is accepted but not consulted beyond
 *   documenting the parity — the `produceState` key-based recompute is the
 *   actual guarantee, identical in strength to a field comparison for a
 *   value with no independent identity to go stale against).
 */
@Composable
private fun MeasuredSourceProvenanceRow(
    provenance: com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance?,
    currentSongId: Long?,
    reduceMotion: Boolean,
) {
    if (provenance == null) return
    if (provenance.normalizationSource != com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS) return
    if (currentSongId == null) return

    val voxDims = LocalVoxDimensions.current
    Spacer(modifier = Modifier.height(voxDims.spacerXs))
    Text(
        // Wraps rather than clips (registry.L1/L2): the measured figure must never be cut
        // off on a narrow Charta tile (Compact-Short, the low end of the artwork fraction).
        text = chartaLoudnessLine(provenance),
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    // The two disclosure lines below run past a narrow Charta tile, so they take the same
    // always-on intra-cell marquee as ChartaTagColumn's provenance rows (the explicit-gate marquee of registry.L2's
    // Pipeline / metadata intra-cell marquee sub-case, here on a lone row, fillMaxWidth; static Ellipsis under reduce-motion per registry.L3).
    val marquee = Modifier
        .fillMaxWidth()
        .then(if (reduceMotion) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE))
    if (provenance.isDsd && provenance.hasStoredMeasurement) {
        // Display-time DSD-cohort derivation (no
        // schema column) — disclosed here, never a bare claim:
        // the provenance is surfaced as decimation-derived.
        Text(
            text = "Measured by decimation (DSD source)",
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    if (provenance.displayTier == "Measured" &&
        provenance.boostLimit != com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE
    ) {
        // A called-for boost the track's peak did not allow — disclosed
        // plainly rather than silently landing short of target
        // (GainSourceCascade.clampToTruePeak's own "no bare claims" law).
        // The two causes are told apart.
        // "No valid peak measurement" applies only to a track without a peak;
        // a track that HAS a peak and is simply held at its ceiling reads the
        // one law's limit (display-only).
        // Gated to the "Measured" tier only
        // — the cold cascade's non-measured fallback tiers never
        // attempt a peak-bounded boost, so a stray flag there would be
        // a category error, not a real disclosure.
        Text(
            text = chartaBoostLimitLine(provenance.boostLimit),
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
}

/**
 * `KB`/`MB`/`GB` file-size formatter for the Charta's provenance row. Local to this file —
 * [ManageDuplicatesScreen.kt]'s `formatBytes` is `private` to its own file and not a shared
 * util; this mirrors its bucketing exactly rather than widening that function's visibility
 * for a single cross-file caller.
 */
private fun formatChartaFileSize(bytes: Long): String {
    if (bytes <= 0) return ""
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return when {
        mb >= 1024.0 -> "%.2f GB".format(mb / 1024.0)
        mb >= 1.0 -> "%.1f MB".format(mb)
        else -> "%d KB".format(bytes / 1024)
    }
}

// Un-recorded @Preview fixtures for ChartaTagColumn's six pressing-provenance rows.
// Design-time render-proof only — NOT wired to the screenshot-test / @PreviewTest
// golden-recording harness (deliberately: the reference PNGs are NOT to be
// touched). Mock data mirrors the SettingsScreen.kt
// @Preview idiom (mock*() builder + VoxMachinaSecundusTheme wrapper).

/** Mock [Song] for the populated-provenance preview — matching id with [mockChartaProvenancePopulated]. */
private fun mockChartaSongForProvenancePreview(): Song = Song(
    id = 1L,
    title = "Symphony No. 2 \"Resurrection\"",
    artist = "Gustav Mahler",
    album = "Mahler: Symphony No. 2",
    albumId = 1L,
    durationMs = 5_400_000L,
    uri = "content://song/1",
    albumArtUri = null,
    folderPath = "/storage/emulated/0/Music/Mahler",
    dateAdded = 0L,
)

/** Mock populated [ChartaProvenance] — id matches [mockChartaSongForProvenancePreview]. */
private fun mockChartaProvenancePopulated(): com.voxmachinaaudio.player.data.db.ChartaProvenance =
    com.voxmachinaaudio.player.data.db.ChartaProvenance(
        id = 1L,
        albumMedia = "SACD",
        albumVersion = "Remastered 2011",
        albumCatalogNumber = "477 9328",
        composer = "Gustav Mahler",
        recordLabel = "Deutsche Grammophon",
        albumBarcode = "0028947793281",
        // All eight fields, matching the
        // "Now-Playing Charta = full per-track set" scope.
        genre = "Classical",
        isrc = "DEA630500123",
        style = "Symphony",
        country = "Germany",
        producer = "Rainer Maillard",
        engineer = "Rainer Maillard",
        mixer = "Rainer Maillard",
        releaseDate = "2011-03-14",
    )

/**
 * Render-proof (a): all six pressing-provenance rows populated, [ChartaProvenance.id]
 * matching the displayed [Song]'s id — the common-case render.
 */
@Preview(name = "ChartaTagColumn — Provenance Populated", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun ChartaTagColumnProvenancePopulatedPreview() {
    VoxMachinaSecundusTheme {
        Column(modifier = Modifier.background(MatteBlack).padding(16.dp)) {
            ChartaTagColumn(
                song = mockChartaSongForProvenancePreview(),
                provenance = mockChartaProvenancePopulated(),
            )
        }
    }
}

/**
 * Render-proof (b): `provenance = null` — honest absence (charter.§I.1). No
 * pressing-provenance row renders; the rest of the bibliographic column (title,
 * artist, album, etc.) is unaffected.
 */
@Preview(name = "ChartaTagColumn — Provenance Absent", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun ChartaTagColumnProvenanceAbsentPreview() {
    VoxMachinaSecundusTheme {
        Column(modifier = Modifier.background(MatteBlack).padding(16.dp)) {
            ChartaTagColumn(
                song = mockChartaSongForProvenancePreview(),
                provenance = null,
            )
        }
    }
}

// ---- Artwork Card ----

/**
 * Opacity of the whole Now Playing cover card (the art and its 80% black plate as one), so
 * the ambient shows faintly through it. Applied ONLY at the caller `graphicsLayer`s: the
 * rack-focus art, the centre card and the peek card (the vignettes take the same factor).
 * Never inside [TrackArtworkCard]: its placeholder and error branches inherit the caller's
 * layer, and a second alpha would compound to 0.81.
 */
internal const val COVER_CARD_ALPHA = 0.90f

@Composable
private fun TrackArtworkCard(
    display: TrackDisplay,
    modifier: Modifier = Modifier,
    spinPeriodMs: Int = 10_000,
    spinning: Boolean = true,
) {
    if (display.artworkUri != null) {
        Box(modifier = modifier.clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp)).background(MatteBlack.copy(alpha = 0.8f)),
            contentAlignment = Alignment.Center) {
            // Coil crossfade — ImageRequest.Builder.
            // crossfade(true) fades from previously-displayed image to
            // newly loaded one on load-complete, preventing a hard snap to placeholder during
            // cold-cache decode.
            SubcomposeAsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(display.artworkUri)
                    .crossfade(true)
                    .build(),
                contentDescription = "Album art",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                success = { SubcomposeAsyncImageContent() },
                error = {
                    VinylGroovePlaceholder(
                        modifier = Modifier.fillMaxSize(),
                        spinning = spinning,
                        cornerRadius = 0f,
                        spinPeriodMs = spinPeriodMs,
                    )
                },
            )
        }
    } else {
        VinylGroovePlaceholder(modifier = modifier, spinning = spinning, spinPeriodMs = spinPeriodMs)
    }
}

/**
 * Pure predicate
 * extracted from [RackFocusArt]'s caller-side fire decision in [NowPlayingScreen], mirroring
 * [shouldDismissCharta]'s extraction shape (plain-JVM, no Compose, unit-testable without the
 * project-wide-broken `createComposeRule` harness — see `ChartaDismissGuardTest`).
 *
 * Fires (returns `true`) iff ALL of:
 * - [newArtworkUri] differs by identity from [lastCommittedArtworkUri] (covers cover→cover,
 *   both null↔URI crossings; same non-null URI and null→null are no-ops).
 * - [advanceWasManual] is `false` (manual pager-swipe is the sole manual visual — the
 *   pull is inert on manual skip).
 * - [canBlur] is `true` (API gate: below API 31 the incoming/outgoing layers'
 *   `@RequiresApi(S)` `blurredAlphaLayer` calls are unreachable — never fire the pull there;
 *   the plain, non-crashing `TrackArtworkCard` crossfade renders instead).
 *
 * Does NOT decide whether [lastCommittedArtworkUri] advances — that latch commits on ANY
 * identity change regardless of this predicate's result (see the call site in
 * [NowPlayingScreen]), so the next comparison is always against the correct baseline even on a
 * no-fire face (manual skip, below-API-31, or same/null-null no-op).
 */
internal fun shouldFireRackFocus(
    newArtworkUri: String?,
    lastCommittedArtworkUri: String?,
    advanceWasManual: Boolean,
    canBlur: Boolean,
): Boolean = newArtworkUri != lastCommittedArtworkUri && !advanceWasManual && canBlur

/**
 * Natural-auto-advance center-page art transition: a
 * two-layer defocus→refocus rack pull between the outgoing and incoming album covers, in
 * place. **NEW sibling composable, not a reuse of [CantorDissolutionRackFocus]** — that
 * primitive is art→*catalog* (bottom = art, top = the Cantor panel content) on a stay-open
 * `Transition<Boolean>` with persistent rest-open scrim alphas. There is no art→art core to
 * extract. This composable is
 * [ChartaReveal]'s shape (guard-exits-at-rest, no persistent scrim, one-way reveal, vignette
 * decoupled — same file, same idiom) pointed at two art painters instead of art→catalog.
 *
 * **Rest-exit is a dual guard, not a single `progress == 0` check.**
 * Internally this composable renders through `progress <= 1f`
 * — i.e. it always paints once mounted, including the terminal `progress == 1f` frame (see the
 * in-body comment on that guard for why the terminal frame must render). The ACTUAL lifetime
 * fence is external: the CALLER's `rackFocusActive` (flipped `false` in [onSettled]) decides
 * whether this composable is invoked AT ALL for a given frame. At rest — both before a pull
 * starts and after `onSettled` fires — the caller does not compose this function; it falls
 * back to the plain [TrackArtworkCard]. No `Transition<Boolean>` — [committedKey] changing is
 * itself the one-shot fire signal, driven by a single [Animatable] 0→1 that settles and is
 * discarded.
 *
 * **Handoff-out / no-luminance-step.** The incoming-art layer renders via
 * the SAME Coil call shape as [TrackArtworkCard] — `SubcomposeAsyncImage` inside an identical
 * `MatteBlack.copy(alpha = 0.8f)`-backed, corner-clipped `Box` — with `crossfade(false)`
 * (this composable already owns the cross-blur animation; a second Coil-level crossfade would
 * double-animate). Reusing the exact backing/clip/Coil-path means the terminal frame
 * (`progress == 1`, `topBlurPx == 0`, `topAlpha == 1`) is pixel-identical to what
 * [TrackArtworkCard] renders at rest for the same [incomingArtworkUri] — no pop on handoff.
 * The outgoing layer uses `rememberAsyncImagePainter` (matching the existing edge-page/
 * rack-focus-adjacent plumbing at this file's pager `page` scope) since it only ever
 * defocuses OUT and is discarded — no handoff obligation on that side.
 *
 * **Vignette decouple.** This composable drives NO vignette and NO scrim of its own.
 * [AlbumArtVignette] is mounted by the caller as page-1's next sibling AFTER this composable
 * in source order (Compose Box z-stacks by composition order — later = higher z), exactly as
 * it already does after [TrackArtworkCard] — so the vignette gradient paints ABOVE both art
 * layers here, same as it paints above the plain card at rest. No shared-`cantorProgress`
 * coupling with the Cantor path (own local progress only).
 *
 * **Cancel-restart.** `LaunchedEffect(committedKey)` — a new [committedKey] (a fresh
 * natural advance mid-ramp) cancels the running coroutine (structured-concurrency default:
 * `LaunchedEffect` keyed on a changing key cancels-and-restarts) before it can leave a
 * dangling job. The [Animatable] itself is `remember`-keyed on the SAME [committedKey], so
 * the old instance (and its captured outgoing painter) is discarded with the old coroutine,
 * not reused — no stale outgoing painter can leak into the new ramp. The new ramp's own
 * outgoing layer is [outgoingArtworkUri] as of the NEW commit (whatever was displayed the
 * instant the second advance landed), so a rapid re-advance reads as one continuous pull
 * with a mid-flight retarget, not a freeze-then-restart.
 *
 * @param committedKey The latched `(artworkUri, advanceWasManual)` identity from the
 *   rebind commit — changing this key is the ONLY fire signal. Callers must not construct a
 *   fresh key on every recomposition; it must be stable across recompositions that don't
 *   represent a genuine committed advance (see the `stagedTrackKey`/`advanceWasManual` latch
 *   above in [NowPlayingScreen]).
 * @param outgoingArtworkUri The art URI the center page displayed immediately before this
 *   pull began — defocuses out over the ramp. Null renders no outgoing layer (no-art
 *   outgoing face; see [NowPlayingScreen]'s identity-fire rule for when this composable is
 *   even invoked on a null-involved crossing).
 * @param incomingArtworkUri The art URI the center page is advancing TO — focuses in over the
 *   ramp and is what remains after handoff to [TrackArtworkCard].
 * @param reduceMotion Caller-supplied `TRANSITION_ANIMATION_SCALE == 0f` signal — collapses
 *   the ramp to an instant `snap`.
 * @param onSettled Invoked once, off the main ramp coroutine's completion, so the caller can
 *   tear down (stop invoking this composable and fall back to [TrackArtworkCard]).
 * @param modifier Applied to the outermost clipped [BoxWithConstraints]. Callers mirror
 *   [TrackArtworkCard]'s modifier exactly (sibling-modifier-mirror posture) so the pull shares
 *   the tile's exact bounds, rounded-corner clip, and gesture/scale modifiers.
 * @param groupFade The cover card's share of the stack, read in draw/layer lambdas: the factor the
 *   whole pull is faded by (see [groupFadeAlphas]). [COVER_CARD_ALPHA] at rest; while a Cantor
 *   dissolution is drawing, the caller passes the same share the centre card would take.
 */
@Composable
private fun RackFocusArt(
    committedKey: Any,
    outgoingArtworkUri: String?,
    incomingArtworkUri: String?,
    reduceMotion: Boolean,
    onSettled: () -> Unit,
    modifier: Modifier = Modifier,
    groupFade: () -> Float = { COVER_CARD_ALPHA },
) {
    // One-shot progress, keyed on committedKey: a new key discards this Animatable
    // (and any painter state built off the old one) rather than retargeting an existing
    // instance (a new sibling per commit), so no stale outgoing painter can survive.
    val progressAnim = remember(committedKey) { Animatable(0f) }
    // The cover card's translucency (groupFade(), COVER_CARD_ALPHA at rest; the card's share while
    // a Cantor dissolution is drawing) is carried by the layers themselves, not by
    // a group layer around them: each drawn layer's alpha is its HEAD alpha reshaped by
    // [groupFadeAlphas] so the stack reads exactly as a group fade would, and at rest (progress 1)
    // it is the incoming art alone at COVER_CARD_ALPHA, identical to TrackArtworkCard's layer.
    // Stack, bottom first: outgoing plate (0.8), outgoing art (1 - p) [both only with an outgoing
    // art], incoming layer (p; its own 0.8 plate and art are one unit inside it).
    // Read only inside draw/layer lambdas (deferred), never at composition scope.
    val hasOutgoing = outgoingArtworkUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    fun fadedAlphas(): List<Float> {
        val p = progressAnim.value
        return if (hasOutgoing) {
            groupFadeAlphas(groupFade(), listOf(0.8f, 1f - p, p))
        } else {
            groupFadeAlphas(groupFade(), listOf(p))
        }
    }
    LaunchedEffect(committedKey) {
        if (reduceMotion) {
            progressAnim.snapTo(1f)
        } else {
            progressAnim.animateTo(1f, animationSpec = tween(durationMillis = 500, easing = EaseInOutCubic))
        }
        onSettled()
    }

    // Progress is NOT read at composition scope here.
    // Reading `progressAnim.value` as a composable-scope `val` would make this
    // whole subtree — including SubcomposeAsyncImage/BoxWithConstraints — recompose every
    // frame for the ~500ms ramp, mid-tier jank. The two art layers below compose ONCE (their
    // remembered requests/painters are already stable across recomposition); the animated
    // blur-radius + alpha are read INSIDE the blurredAlphaLayer lambda-param overload's
    // graphicsLayer{} lambda, deferred to the draw/layer phase.
    //
    // Guard-exits-at-rest (dual guard — see class KDoc): this internal `progress <= 1f`
    // check is ALWAYS true once this composable is mounted (Animatable range is [0,1]) — it
    // is not the lifetime fence, the caller's `rackFocusActive` is. We render THROUGH the
    // terminal progress==1f frame — at 1f the incoming layer is sharp (blur 0, alpha 1) and
    // pixel-identical to TrackArtworkCard's rest render, bridging the frame between the last
    // ramp frame and the caller swapping to TrackArtworkCard. A one-frame BLANK there would cause the
    // "flicker at final settle".
    BoxWithConstraints(
        modifier = modifier.clip(RoundedCornerShape(ARTWORK_PANEL_CORNER_RADIUS_DP.dp)),
    ) {
        val density = LocalDensity.current

        // Container-relative maxBlurDp (I1 reuse discipline) — identical formula to
        // ChartaReveal/CantorDissolutionRackFocus: panelMinDimen * 0.065f, [8,48]dp.
        // maxBlurPx itself is stable across the ramp (depends only on container size/density,
        // not on progress) so it is safe to compute at composition scope.
        val panelMinDimen = minOf(maxWidth, maxHeight)
        val maxBlurDp = (panelMinDimen.value * 0.065f).coerceIn(8f, 48f).dp
        val maxBlurPx = with(density) { maxBlurDp.toPx() }

        // ── Outgoing (bottom) layer — defocuses out ────────────────────────────
        // rememberAsyncImagePainter (not SubcomposeAsyncImage): this layer only ever
        // defocuses OUT and is discarded at settle — no handoff-continuity obligation,
        // matching the existing edge-page rack-focus-adjacent painter plumbing in this
        // same pager scope (page-level asyncPainter above).
        //
        // API gate: this local SDK check is REQUIRED — not merely defensive. The runtime
        // canBlur fence at the call site makes RackFocusArt unreachable below API 31, but Lint's
        // NewApi check cannot see that cross-composable dataflow, so the @RequiresApi(S)
        // blurredAlphaLayer call below needs a LEXICALLY-LOCAL SDK_INT guard or `:app:lintDebug`
        // fails the build. The incoming layer carries the same guard.
        if (outgoingArtworkUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val context = LocalContext.current
            val outgoingRequest = remember(outgoingArtworkUri) {
                ImageRequest.Builder(context).data(outgoingArtworkUri).allowHardware(false).build()
            }
            val outgoingPainter = rememberAsyncImagePainter(model = outgoingRequest)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind { drawRect(MatteBlack, alpha = fadedAlphas()[0]) },
            ) {
                Image(
                    painter = outgoingPainter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blurredAlphaLayer(
                            blurRadiusPx = { lerp(0f, maxBlurPx, progressAnim.value) },
                            alpha = { fadedAlphas()[1] },
                        ),
                )
            }
        }

        // ── Incoming (top) layer — focuses in; SAME Coil path as TrackArtworkCard ──
        // SubcomposeAsyncImage + identical MatteBlack backing +
        // identical corner-clip radius as TrackArtworkCard's rest-state render, so the
        // terminal frame (progress==1, topBlurPx==0, topAlpha==1) is the SAME pixels
        // TrackArtworkCard renders at rest for incomingArtworkUri — no pop at handoff.
        // crossfade(false): this composable already owns the cross-blur animation: a
        // second Coil-level crossfade underneath it would be a second, competing
        // animation on the same pixels (single-art-animation discipline).
        if (incomingArtworkUri != null) {
            // LEXICALLY-LOCAL SDK gate on the blur.
            // The runtime canBlur fence already makes RackFocusArt unreachable below API 31, but
            // Lint's NewApi check does NOT trace the cross-composable canBlur→rackFocusActive
            // dataflow — so this @RequiresApi(S) blurredAlphaLayer call needs its own local
            // SDK_INT check or `:app:lintDebug` fails the build (release-blocking).
            // Mirrors the outgoing layer's guard above. Below-S branch is
            // dead at runtime; it exists only to satisfy the static check.
            val incomingBlur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Modifier.blurredAlphaLayer(
                    blurRadiusPx = { lerp(maxBlurPx, 0f, progressAnim.value) },
                    alpha = { fadedAlphas().last() },
                )
            } else {
                Modifier.graphicsLayer { alpha = fadedAlphas().last() }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(incomingBlur)
                    .background(MatteBlack.copy(alpha = 0.8f)),
                contentAlignment = Alignment.Center,
            ) {
                // Remember the request keyed on the
                // URI so it is STABLE across the per-frame recompositions the progress animation
                // drives. Built inline, a fresh ImageRequest each frame made SubcomposeAsyncImage
                // re-resolve its load repeatedly, flashing the error/placeholder slot a few times
                // through the ramp. Progress is read only inside the graphicsLayer lambda
                // (deferred read, see above), so this composable recomposes once; the keyed remember
                // still matters because the ImageRequest identity discipline must hold if a
                // composition-scope progress read is ever reintroduced.
                val incomingContext = LocalContext.current
                val incomingRequest = remember(incomingArtworkUri) {
                    ImageRequest.Builder(incomingContext)
                        .data(incomingArtworkUri)
                        .crossfade(false)
                        // Mirrors the global
                        // SingletonImageLoader default (allowHardware(false) — VoxMachinaApplication.kt:101)
                        // for local readability at this call site, not a behavioral override.
                        .allowHardware(false)
                        .build()
                }
                SubcomposeAsyncImage(
                    model = incomingRequest,
                    contentDescription = "Album art",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    success = { SubcomposeAsyncImageContent() },
                    error = {
                        VinylGroovePlaceholder(
                            modifier = Modifier.fillMaxSize(),
                            spinning = true,
                            cornerRadius = 0f,
                        )
                    },
                )
            }
        } else {
            // Incoming face is the no-art placeholder — crossing INTO placeholder still
            // fires (I6: cover↔placeholder crossings fire), but the placeholder itself
            // has no blur-worthy bitmap; fade its alpha in directly, no blurredAlphaLayer.
            // Deferred read: alpha is read inside the graphicsLayer lambda, same discipline
            // as the two art layers above.
            Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = fadedAlphas().last() }) {
                VinylGroovePlaceholder(modifier = Modifier.fillMaxSize(), spinning = true)
            }
        }
    }
}

// ---- Title + Artist Panel (inside Crossfade) ----

/**
 * Title + artist metadata panel rendered inside the pager's Crossfade.
 *
 * @param display The track to display, or null when no track is loaded.
 * @param onTitleTap Invoked when the listener taps the title [Text]. Null when no tap
 *   handler should be wired (edge pages, or when the title string is blank). The
 *   [Modifier.combinedClickable] is conditionally absent — not merely disabled — when
 *   the title is blank, so no visual ripple affordance or long-press handler is ever
 *   present in the sentinel state. (100%
 *   mirror of the artist tap mechanism below.)
 * @param onTitleLongPress Invoked on long-press of the title [Text]. Mirrors the artist
 *   long-press gesture (Pipeline Peek, with haptic feedback). Suppressed alongside
 *   [onTitleTap] — the bare [Modifier] branch covers both. Null when no long-press handler
 *   should be wired (edge pages). Gesture parity with the artist long-press.
 * @param onArtistTap Invoked when the listener taps the artist-name [Text]. Null when
 *   no tap handler should be wired (edge pages, or when the artist string is suppressed
 *   by [ARTIST_TAP_SENTINELS] / Invariant 4). The [Modifier.combinedClickable] is
 *   conditionally absent — not merely disabled — when the artist tap is suppressed, so
 *   no visual ripple affordance or long-press handler is ever present for sentinel artists.
 * @param onArtistLongPress Invoked on long-press of the artist-name [Text]. Mirrors the
 *   artwork-card long-press gesture (Pipeline Peek, with haptic feedback). Suppressed
 *   alongside [onArtistTap] — the bare [Modifier] branch covers both. Null when no long-press
 *   handler should be wired (edge pages). Gesture parity with the artwork card.
 *
 * **Touch-target note:** [Modifier.minimumInteractiveComponentSize] is explicitly absent.
 * Geometric Canon II.5 touch-target floor is deliberately not applied at this site.
 * Both the artist [Text] and the title [Text] render at their natural typography
 * heights.
 *
 * **Title scroll:** when the title overflows
 * its container AND [titleScrollEnabled] is `true`, the title [Text] is wrapped by
 * [ScrollableTitleText] in a [Modifier.horizontalScroll] with an alpha-only edge-fade
 * mask (`Modifier.fadingEdges`). The existing [Modifier.combinedClickable] is chained
 * through unchanged — tap (add-to-playlist) and long-press (Pipeline Peek) semantics
 * are preserved on the same node. A [NestedScrollConnection] absorber inside the helper
 * consumes residual fling velocity in `onPostFling` only, so a hard fling on a long
 * title cannot leak momentum into the parent `HorizontalPager` and trigger an
 * accidental track snap. Delta-bubble (drag-past-end with finger DOWN) is preserved.
 *
 * @param titleScrollEnabled When `true` (default, center-page mount), an overflowing
 *   title becomes drag-scrollable with edge-fades. When `false` (edge-page mount at
 *   [NowPlayingScreen.kt:2975]), the helper short-circuits to inert single-line
 *   rendering with [TextOverflow.Ellipsis] regardless of title length — edge pages are
 *   `graphicsLayer`-scaled and not intended as interactive surfaces.
 */
@Composable
private fun TrackTitleArtistPanel(
    display: TrackDisplay?,
    onTitleTap: (() -> Unit)? = null,
    onTitleLongPress: (() -> Unit)? = null,
    onArtistTap: ((String) -> Unit)? = null,
    onArtistLongPress: (() -> Unit)? = null,
    titleScrollEnabled: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally) {
        // Title tap entry point.
        // Sentinel suppression: clickable modifier is conditionally absent when the
        // title string is blank. No clickable = no visual ripple affordance in the
        // sentinel state. Structurally identical to the artist combinedClickable below
        // (no interactionSource, no indication = null, no fillMaxWidth on either branch
        // — default Material ripple, text-width hit-rect, centered by enclosing Column).
        val titleString = display?.title ?: ""
        val titleTapSuppressed = titleString.isBlank()
        val titleModifier = if (onTitleTap != null && !titleTapSuppressed) {
            Modifier
                .combinedClickable(
                    onClick = onTitleTap,
                    onLongClick = onTitleLongPress,
                )
        } else {
            Modifier
        }
        ScrollableTitleText(
            text = titleString,
            style = nowPlayingTitleStyle(MaterialTheme.typography, voxDims),
            color = WarmWhiteAccent,
            modifier = titleModifier,
            enabled = titleScrollEnabled,
        )

        // The artist line's room is always reserved: with no artist the slot is a transparent line of the same
        // style (and so the same height), so the title, and the cover above it, never move between tracks.
        Spacer(modifier = Modifier.height(TITLE_ARTIST_GAP_DP.dp))
        val artist = display?.artist ?: ""
        if (artist.isNotEmpty()) {
            // Artist-name tap entry point.
            // Sentinel suppression: clickable modifier is conditionally absent
            // when the artist string matches any ARTIST_TAP_SENTINELS entry case-insensitively.
            // No clickable = no visual ripple affordance for sentinel artists.
            // Touch-target floor (Geometric Canon II.5) is intentionally not applied:
            // the artist and title Text render at their natural typography heights with no
            // minimumInteractiveComponentSize() inflation.
            val tapCallback = onArtistTap
            val tapSuppressed = isArtistTapSuppressed(artist)
            val artistModifier = if (tapCallback != null && !tapSuppressed) {
                Modifier
                    .combinedClickable(
                        onClick = { tapCallback(artist) },
                        onLongClick = onArtistLongPress,
                    )
            } else {
                Modifier
            }
            Text(
                text = artist,
                style = nowPlayingArtistStyle(MaterialTheme.typography, voxDims),
                color = SoftWhite.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = artistModifier,
            )
        } else {
            Text(
                text = " ",
                style = nowPlayingArtistStyle(MaterialTheme.typography, voxDims),
                color = Color.Transparent,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
    }
}

/** The title's style: the one the title line draws with and the budget's measurement reads. */
internal fun nowPlayingTitleStyle(typography: Typography, voxDims: VoxDimensions): TextStyle =
    typography.headlineSmall.copy(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = (23 + voxDims.trackTitleDeltaSp).sp,
        letterSpacing = 0.035.em,
        textAlign = TextAlign.Center,
    )

/** The artist line's style: the one the artist line (and its reserved empty slot) draws with and the budget reads. */
internal fun nowPlayingArtistStyle(typography: Typography, voxDims: VoxDimensions): TextStyle =
    typography.titleMedium.copy(
        fontWeight = FontWeight.Medium,
        fontSize = (17 + voxDims.artistNameDeltaSp).sp,
    )

/** The times row's style (`ElegantSlider`'s two time labels). */
internal fun nowPlayingTimesStyle(typography: Typography): TextStyle =
    typography.bodySmall.copy(fontFeatureSettings = "tnum")

/**
 * The real rendered height of each line in the title block and of the times row, in dp: one single line of a constant
 * sample (never the track's text, so the figures do not change between tracks) laid out against [contentWidthDp] with the
 * exact style the line draws with, Material3's `Trim.None` padding included. The readout's lines are `labelSmall`; its
 * badge is the larger of the plain `labelSmall` line and the monospace one (`BitPerfectBadge`).
 */
internal fun measureNowPlayingText(
    measurer: TextMeasurer,
    density: Density,
    typography: Typography,
    voxDims: VoxDimensions,
    contentWidthDp: Float,
): NowPlayingTextHeights {
    val constraints = Constraints(maxWidth = (contentWidthDp * density.density).toInt().coerceAtLeast(0))
    fun lineDp(style: TextStyle): Float {
        val heightPx = measurer.measure(
            text = "Ag",
            style = style,
            overflow = TextOverflow.Ellipsis,
            softWrap = false,
            maxLines = 1,
            constraints = constraints,
            density = density,
        ).size.height
        return heightPx / density.density
    }
    val label = typography.labelSmall
    return NowPlayingTextHeights(
        titleDp = lineDp(nowPlayingTitleStyle(typography, voxDims)),
        artistDp = lineDp(nowPlayingArtistStyle(typography, voxDims)),
        readoutLineDp = lineDp(label),
        badgeDp = maxOf(lineDp(label), lineDp(label.copy(fontFamily = FontFamily.Monospace))),
        timesRowDp = lineDp(nowPlayingTimesStyle(typography)),
    )
}

/**
 * Drag-to-scroll title [Text] with alpha-only edge-fade mask, used instead of
 * ellipsis-truncation on the Now Playing hero title.
 *
 * **Sticky overflow flag.** [didOverflow] is `remember(text)`-keyed: re-measured from
 * scratch on each track change, and within a single title can only flip false→true
 * (never true→false). Rationale: once the scroll wrapper is active, the inner [Text]
 * is laid out with unbounded width via [Modifier.horizontalScroll], so a subsequent
 * `onTextLayout` would report `didOverflowWidth = false` and unwrap the scroll — a
 * recompose feedback loop. The sticky invariant breaks that loop.
 *
 * **Alpha-only mask.** [fadingEdges] draws a [Brush.horizontalGradient] under
 * [BlendMode.DstIn], so only the source alpha affects the destination. The Now Playing
 * hero sits over ambient backgrounds (Glass Vigil, Vesper Smoke, Noospherica, Aetheric Motes, Lightfall, Singularity, Stained Glass, Chapel,
 * Obsidian, Auramite) that tint the album-art bleed-through; the H12 scrim at
 * [NowPlayingScreen.kt:1534-1553] does NOT control color underneath the title. A color
 * blend would clash with whatever surface is currently lit; alpha-only dissolves into
 * whatever is underneath, album-art-agnostic.
 *
 * **Pager-collision two-path separation.** This helper coexists with the parent
 * `HorizontalPager` at [NowPlayingScreen.kt:1873] via a [NestedScrollConnection]
 * absorber that overrides ONLY `onPostFling` — drag-delta callbacks
 * (`onPreScroll` / `onPostScroll`) are untouched. Result: (1) deliberate
 * drag-past-end with finger DOWN still bubbles to the pager as the intentional
 * track-skip continuation gesture; (2) residual fling velocity after the title's
 * own decay settles is absorbed, so a hard fling cannot accidentally snap to the
 * next page.
 *
 * **Gesture co-existence with [Modifier.combinedClickable].** Compose pointer-input
 * dispatch direction is **inner-modifier-first**: when [TrackTitleArtistPanel]
 * constructs `titleModifier` with `combinedClickable` and passes it as [modifier]
 * here, this helper chains `.then(scrollModifier)` after it — the `horizontalScroll`
 * is therefore the INNER modifier and receives pointer events first. A horizontal
 * drag past `touchSlop` is claimed by `horizontalScroll`; a zero-movement release
 * within tap timeout fires `combinedClickable.onClick`; a hold past
 * `LongPressTimeoutMillis` fires `combinedClickable.onLongClick`. Tap, long-press,
 * and drag-to-scroll all coexist on the same [Text] node.
 *
 * @param enabled When `false`, the helper short-circuits to inert single-line
 *   rendering with [TextOverflow.Ellipsis] regardless of overflow. Edge-page mounts
 *   ([NowPlayingScreen.kt:2975]) pass `false` so the pager's edge cards remain
 *   non-interactive.
 */
@Composable
private fun ScrollableTitleText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    // Once-stamped overflow signal, keyed on text. When the title string changes
    // (track skip), the flag re-measures from scratch; within a single title, the
    // flag is sticky-true so the recompose after onTextLayout does not loop.
    val scrollState = rememberScrollState()
    var didOverflow by remember(text) { mutableStateOf(false) }

    // Reset scroll position on track change so each new title begins at its
    // leading edge.
    LaunchedEffect(text) { scrollState.scrollTo(0) }

    // NestedScroll fling absorber. Consumes residual fling velocity AFTER the
    // title's own decay settles, so a hard fling on a long title cannot leak
    // momentum into the parent HorizontalPager and trigger an accidental track
    // snap.
    //
    // Crucially, this ONLY intercepts onPostFling — scroll-delta callbacks
    // (onPreScroll / onPostScroll) are untouched, so deliberate drag-past-end
    // with finger down still bubbles to the pager as the intentional
    // track-skip continuation gesture.
    val flingAbsorber = remember {
        object : NestedScrollConnection {
            override suspend fun onPostFling(
                consumed: Velocity,
                available: Velocity,
            ): Velocity = available
        }
    }

    val scrollActive = enabled && didOverflow
    // Modifier order matters: fadingEdges MUST be
    // OUTER of horizontalScroll. Inside the chain, the outer modifier wraps
    // the inner's draw output. With fadingEdges outer, its drawWithContent
    // `size` resolves to the VIEWPORT width and the fade strips at 0..16dp
    // and size.width-16dp..size.width land at the visible edges. If
    // fadingEdges were inner, `size` would resolve to the unscrolled Text's
    // natural width (potentially thousands of pixels for a long title) and
    // the fade strips would be drawn off-screen — no visible fade at all.
    val scrollModifier = if (scrollActive) {
        Modifier
            .fadingEdges(scrollState)
            .horizontalScroll(scrollState)
    } else {
        Modifier
    }

    // Box MUST fillMaxWidth so the Text inside receives a bounded horizontal
    // constraint from the parent Column — otherwise softWrap=false lets the
    // Text measure at its natural width and result.didOverflowWidth never
    // fires, leaving didOverflow=false permanently and the helper stuck on
    // the Ellipsis / no-scroll branch. The
    // contentAlignment restores the Column-horizontalAlignment
    // centering for the short-title path where the Text is narrower than
    // the now-fillMaxWidth Box.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (scrollActive) Modifier.nestedScroll(flingAbsorber) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = style,
            color = color,
            maxLines = 1,
            softWrap = false,
            // Clip when scroll is active (Text is laid out with unbounded width;
            // overflow does not fire). Ellipsis when scroll is inactive — restores
            // the truncation signal on edge pages (`enabled = false`) and on
            // short titles.
            overflow = if (scrollActive) TextOverflow.Clip else TextOverflow.Ellipsis,
            onTextLayout = { result ->
                // Sticky: only the first measurement under bounded constraints
                // can flip the flag true. Under the post-flag scroll wrapper, the
                // Text is laid out with unbounded width and would report no
                // overflow; we ignore that signal.
                //
                // hasVisualOverflow is the property
                // tied directly to "was Clip/Ellipsis applied" — the on-screen
                // Ellipsis we observe proves this fires. didOverflowWidth was
                // unreliable in this composition tree (under Crossfade +
                // Column fillMaxWidth + Box fillMaxWidth + softWrap=false the
                // signal failed to propagate even with visible truncation).
                if (!didOverflow && result.hasVisualOverflow) didOverflow = true
            },
            // Defensive accessibility: TalkBack should announce the FULL title
            // regardless of horizontalScroll viewport state. Compose Text exposes
            // its `text` parameter to the accessibility node by default, but
            // under `horizontalScroll` + `softWrap = false` the semantics-vs-clip
            // interaction is not ironclad. Explicit contentDescription forces the
            // full string into the announce path — redundant if the default is
            // already correct, load-bearing if it isn't.
            modifier = modifier
                .semantics { contentDescription = text }
                .then(scrollModifier),
        )
    }
}

/**
 * Alpha-only edge-fade mask for a horizontally-scrolled [Text]. Draws a
 * [Brush.horizontalGradient] with [BlendMode.DstIn] so the source RGB is
 * irrelevant — only the source alpha affects the destination. [Color.Black]
 * here is the alpha-opaque anchor for `DstIn` ("keep destination pixel"),
 * NOT a paint color; the RGB channels are discarded by the blend mode.
 *
 * The 16.dp fade width is a sub-bucket visual sentinel — dissolution
 * aesthetic, bucket-invariant by design (analogous to the H12 scrim's
 * 80.dp depth at [NowPlayingScreen.kt:1534-1553] — comment block 1534-1539,
 * `Box` with `height(80.dp)` at 1540-1553). A wider fade on Large would
 * mask MORE glyphs proportional to font size, not the same fraction, which
 * would degrade legibility on the exact bucket where the title is largest.
 * Therefore the fade width is intentionally NOT bucketed via `VoxDimensions`.
 *
 * RTL: under [LayoutDirection.Rtl], scroll semantics flip ([ScrollState.value]
 * tracks the RTL-leading position correctly), but [Modifier.drawWithContent]
 * operates in physical canvas pixels and does NOT auto-mirror. The
 * `startX` / `endX` coordinates AND the gradient color order for leading vs
 * trailing draws are swapped here based on [LocalLayoutDirection] so the
 * alpha-zero anchor sits at the OUTER physical edge in both LTR and RTL.
 */
private fun Modifier.fadingEdges(scrollState: ScrollState): Modifier =
    this.composed {
        val layoutDirection = LocalLayoutDirection.current
        graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val fadeWidthPx = 16.dp.toPx()
                val maxValue = scrollState.maxValue
                val showLeading = scrollState.value > 0
                val showTrailing = scrollState.value < maxValue
                val isRtl = layoutDirection == LayoutDirection.Rtl

                // Leading edge: where the title BEGINS. LTR = physical left,
                // RTL = physical right.
                if (showLeading) {
                    val (sx, ex) = if (isRtl) {
                        size.width - fadeWidthPx to size.width
                    } else {
                        0f to fadeWidthPx
                    }
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = if (isRtl) {
                                listOf(Color.Black, Color.Transparent)
                            } else {
                                listOf(Color.Transparent, Color.Black)
                            },
                            startX = sx,
                            endX = ex,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
                // Trailing edge: where the title ENDS. LTR = physical right,
                // RTL = physical left.
                if (showTrailing) {
                    val (sx, ex) = if (isRtl) {
                        0f to fadeWidthPx
                    } else {
                        size.width - fadeWidthPx to size.width
                    }
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = if (isRtl) {
                                listOf(Color.Transparent, Color.Black)
                            } else {
                                listOf(Color.Black, Color.Transparent)
                            },
                            startX = sx,
                            endX = ex,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
    }

// ---- Diagnostics Panel (outside Crossfade — reads live engine state) ----

@Composable
internal fun TrackDiagnosticsPanel(source: SourceMetadata?,
    render: RenderTruth?,
    shouldFlash: Boolean = false,
    trackKey: Long? = null,
    // Merged pipeline diagnostics for heretical badge display.
    // When pipelineDiag is HereticalDiagnostics, the heretical badge replaces the
    // engine-path fidelity badge. Null-safe: existing callers omit it, heretical path
    // threads it in.
    pipelineDiag: PipelineDiagnostics? = null,
    // The share image's rendering of this panel — the same lines and badge, with the BIT PERFECT
    // badge settled and static (no binary scramble, no flicker) and the heretical badge wrapping rather than truncating.
    shareMode: Boolean = false,
) {
    // Format transition flash — brief alpha pulse when fidelity/format changes between tracks.
    // Delayed past the Crossfade (450ms) so the panel fades in first, then the badge pulses.
    val flashAnim = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        if (shouldFlash) {
            kotlinx.coroutines.delay(450)
            flashAnim.snapTo(0.3f)
            flashAnim.animateTo(1f, tween(400, easing = FastOutSlowInEasing))
        }
    }

    // Share mode: the colour step reaches the neutral greys only (the badge colours are opaque and coloured). `labelSmall` is already SemiBold,
    // which the weight step keeps, so the panel's weight does not change.
    val dimText = if (shareMode) DimWhite.shareLifted() else DimWhite
    val softText = if (shareMode) SoftWhite.shareLifted() else SoftWhite
    val labelStyle = MaterialTheme.typography.labelSmall.let { base ->
        if (shareMode) base.copy(fontWeight = base.fontWeight?.shareLifted()) else base
    }

    Column(modifier = Modifier.fillMaxWidth().heightIn(min = READOUT_MIN_DP.dp)
        .graphicsLayer { alpha = flashAnim.value },
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(modifier = Modifier.height(READOUT_TOP_SPACER_DP.dp))
        val dsdRender = render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.DsdRender
        // A modulated render is a SIBLING of DsdRender, so the
        // `as? DsdRender` above does not match it. It is named here, first, and draws the source
        // and the DSD rate it was modulated to - never the wire alone as if it were untouched DSD.
        val modulatedRender = render as? com.voxmachinaaudio.player.audio.diagnostics.RenderTruth.ModulatedDsdRender
        if (modulatedRender != null) {
            Text(
                text = com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation.formatLine(modulatedRender),
                style = labelStyle,
                color = dimText,
            )
        } else if (dsdRender != null) {
            // DSD format line: "DSD64 · DoP" or "DSD64 · Native"
            val transportLabel = when (dsdRender.transportMode) {
                com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode.DOP -> "DoP"
                com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode.NATIVE -> "Native"
            }
            Text(
                text = "${formatDsdRate(dsdRender.dsdRateHz)} \u00B7 $transportLabel",
                style = labelStyle,
                color = dimText,
            )
        } else if (source != null) {
            val isDsdSource = source.codec.startsWith("DSD")
            val infoText = if (isDsdSource) {
                // DSD via sovereign decimator (PCM fallback). Show DSD rate + "PCM".
                // SourceMetadataFactory.forDsd() stores the DSD bit rate directly
                // in sampleRateHz (e.g., 5,644,800 for DSD128). No multiplication needed.
                val rateName = formatDsdRate(source.sampleRateHz.toLong())
                "$rateName \u00B7 PCM"
            } else {
                buildString {
                    append(source.codec)
                    if (source.bitDepth != null) append(" \u00B7 ${source.bitDepth}-bit \u00B7 ${formatSampleRate(source.sampleRateHz)}")
                    else if (source.bitrateKbps != null) append(" \u00B7 ${source.bitrateKbps} kbps")
                }
            }
            Text(text = infoText, style = labelStyle, color = dimText)
        }

        // Heretical badge takes priority over render-path badge.
        val hereticalSnap = (pipelineDiag as? HereticalDiagnostics)?.snapshot
        if (hereticalSnap != null) {
            // NO 4dp spacer here. Engine layout is:
            //   [shared 8dp] → format/provenance line → 4dp → badge.
            // The 4dp lives BETWEEN the provenance line and the badge (see below).
            // Source provenance line — mirrors the USB badge's format line above the badge.
            // DSD source: "DSD64 · 2.82 MHz".
            // PCM source: "FLAC · 24-bit · 96 kHz" — mirrors the USB line at :5251 content shape.
            val sourceProvenanceText: String = if (hereticalSnap.isDsdSource) { // V.6-D
                // DSD source — show rate label + frequency, matching USB DSD line shape.
                val rateName = hereticalSnap.dsdRateLabel ?: hereticalSnap.sourceFormatLabel ?: "DSD"
                val freqStr = if (hereticalSnap.dsdFrequencyHz > 0L)
                    "${"%.2f".format(hereticalSnap.dsdFrequencyHz / 1_000_000.0)} MHz"
                else rateName
                "$rateName · $freqStr"
            } else {
                // Mirrors OWN standard shape (NowPlayingScreen.kt:5251-5255).
                // Lossless: "codec · N-bit · rate". Lossy-with-kbps: "codec · K kbps" (no rate).
                // Unknown/no-bitrate: bare codec only. Matches buildString at NowPlayingScreen.kt:5251.
                val codecLabel = hereticalSnap.sourceFormatLabel ?: "PCM"
                val rateKhz = formatSampleRate(hereticalSnap.sourceSampleRateHz)
                buildString {
                    append(codecLabel)
                    if (hereticalSnap.sourceBitsPerSample != null)
                        append(" · ${hereticalSnap.sourceBitsPerSample}-bit · $rateKhz")
                    else if (hereticalSnap.sourceBitrateKbps != null)
                        append(" · ${hereticalSnap.sourceBitrateKbps} kbps")
                }
            }
            Text(
                text = sourceProvenanceText,
                style = labelStyle,
                color = dimText,
            )
            // No ReplayGain-yield line is drawn here and the Pipeline Card has no matching native DSD row:
            // the yield to native DSD is engine behaviour, recorded in the diagnostics snapshot and drawn on no surface.
            // The layout budget (`NowPlayingTextHeights.readoutDp`) models exactly one format line and the badge, under the
            // top spacer and over the gap. This panel is two lines on every route — do not add a third without amending it.
            // 4dp spacer AFTER provenance line, BEFORE badge — mirrors the USB path.
            Spacer(modifier = Modifier.height(READOUT_LINE_GAP_DP.dp))
            // Badge is route-type only — "HERETICAL · <ROUTE TYPE>".
            // Codec detail lives in the BT LINK stage of the pipeline card.
            // Driven by outputRoute (the witnessed AudioTrack routed device type).
            // DSD sources on the heretical path are always decimated
            // to PCM (AudioTrack cannot carry native/DoP) — DECIMATED is inserted as a
            // fidelity fact before the route label when isDsdSource is true.
            // When isNativeDsd, the DSD bitstream was NOT decimated;
            // the badge reads "HERETICAL · NATIVE DSD · <route>" instead.
            val routeSuffix: String = when (hereticalSnap.outputRoute) {
                is HereticalRoute.Speaker -> "SPEAKER"
                is HereticalRoute.Wired -> "WIRED"
                is HereticalRoute.UsbShared -> "USB (SHARED)"
                is HereticalRoute.Bluetooth -> "BLUETOOTH"
            }
            Text(
                text = hereticalBadgeText(posture = hereticalSnap.posture, isDsdSource = hereticalSnap.isDsdSource, routeSuffix = routeSuffix, isNativeDsd = hereticalSnap.witnessesNativeDsd),
                style = labelStyle,
                color = BadgeHeretical,
                // (Share mode wraps instead: the image never truncates.)
                // Single-line + ellipsis. The longest posture
                // ("PENITENT · GRANTED · RESAMPLE") would otherwise soft-wrap at Compact width /
                // large font scale, breaking this badge's height alignment with the sibling
                // USB-path fidelity badge below. Truncation is preferred to a mismatched 2-line badge.
                maxLines = if (shareMode) Int.MAX_VALUE else 1,
                overflow = if (shareMode) androidx.compose.ui.text.style.TextOverflow.Clip else androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        } else if (render != null) {
            Spacer(modifier = Modifier.height(READOUT_LINE_GAP_DP.dp))
            // Fidelity badge — clean, no DSD suffix. Transport info is in the
            // format line above ("DSD64 · DoP"). Badge stays pure signal integrity.
            //
            // The engine recomputes
            // RenderFidelity live on every EQ/Convolver hot-swap via
            // PlaybackEngine.recomputeLiveFidelity → diagnosticsPublisher.updateRenderFidelity.
            // The UI reads `render.fidelity` directly with NO override block —
            // per diag.F5 (Classification Purity), no UI-side reclassification.
            when (render.fidelity) {
                RenderFidelity.BIT_PERFECT ->
                    if (shareMode) {
                        // The badge's resolved frame, held still: the locked text, in the badge's own style.
                        Text(
                            "BIT PERFECT",
                            style = labelStyle,
                            fontFamily = FontFamily.Monospace,
                            color = BadgeBitPerfect,
                        )
                    } else {
                        BitPerfectBadge(trackKey = trackKey)
                    }
                RenderFidelity.DIGITALLY_ATTENUATED ->
                    Text("DIGITALLY ATTENUATED", style = labelStyle, color = softText)
                RenderFidelity.LOSSLESS_PROCESSING ->
                    Text("LOSSLESS PROCESSING", style = labelStyle, color = BadgeLosslessProcessing)
                RenderFidelity.DSP_ACTIVE ->
                    Text("DSP ACTIVE", style = labelStyle, color = BadgeDspActive)
                RenderFidelity.LOSSLESS_PROCESSING_ATT ->
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = BadgeLosslessProcessing)) { append("LOSSLESS PROCESSING") }
                            withStyle(SpanStyle(color = softText)) { append(" · ATT") }
                        },
                        style = labelStyle,
                    )
                RenderFidelity.DSP_ACTIVE_ATT ->
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = BadgeDspActive)) { append("DSP ACTIVE") }
                            withStyle(SpanStyle(color = softText)) { append(" · ATT") }
                        },
                        style = labelStyle,
                    )
                // Its own badge, never a sub-badge. The token is provisional
                // (the swatch and the 13-character width pin are still open).
                RenderFidelity.DSD_MODULATED ->
                    Text(MODULATED_DSD_DISPLAY_NAME.uppercase(), style = labelStyle, color = BadgeDsdModulated)
            }
        }
    }
}

// ---- BIT PERFECT badge — binary dissolve ----
//
// On every trackKey change, the badge plays a resolution event followed by a
// persistent low-rate flicker that runs as long as the badge is mounted. The
// timeline below uses TWO concurrent tracks — a continuous shrink track that
// runs from 0 to 1.4 s, and a phase-state machine that drives scramble mode,
// alpha, resolution progress, and flickers. The two tracks DELIBERATELY OVERLAP:
// the outer chars are still being trimmed away while the inner letters begin
// locking in.
//
//   Shrink track (0–1.4s):  21-char wide-field binary symmetrically narrows to
//                           11 chars via cubic ease-in-out — five trim steps,
//                           one char from each side per step. Early trims slow,
//                           mid-shrink accelerates, final trim eases into the
//                           11-char lock. Independent of the phase machine.
//
//   Phase 0 (0–0.2s):       Pure-random scramble at the current shrink width.
//                           Alpha rises 0→1 over this window so the chaos fades
//                           in. No target lock yet — every char is just a bit.
//   Phase 1 (0.2–1.0s):     Target-shaped scramble. The inner 11 slots are now
//                           keyed to the letter positions Phase 2 will resolve,
//                           but still all random bits. Outer chars (still present
//                           because the shrink track is mid-flight) are random
//                           and burn off as the shrink trims them.
//   Phase 2 (1.0–2.5s):     The 11 positions resolve in a random order over 1.5s.
//                           Resolve BEGINS ~400 ms BEFORE the shrink finishes —
//                           outer trim and inner reveal overlap for the first
//                           ~400 ms, the most cinematic moment of the dissolve.
//   Phase 3 (2.5–4.2s):     Locked text holds. Three flickers fire — one per
//                           ~567 ms sub-window, each at a random offset within
//                           its sub-window and at a random non-space position,
//                           lasting 70 ms.
//   Phase 4 (4.2–5.0s):     Brief silent dwell. Locked text rests; no flickers.
//   Phase 5 (5.0s+):        Persistent reduced-rate flicker. One 70 ms single-
//                           position flicker every 2.5–5 s (random interval) for
//                           as long as the badge is mounted. Frame loop never
//                           exits — the cost is one no-op `withFrameNanos` per
//                           ~16 ms, negligible.
//
// The container is pinned to the width of "BIT PERFECT" rendered in the labelSmall
// monospace style via an invisible width-anchor Text, so layout never shifts. While
// the shrink track is still running the wider text draws OUTSIDE the anchor's
// measured bounds — Box does not clip by default, so neighboring layout is
// undisturbed; the wider chars simply paint over the surrounding empty pixels of
// the badge slot.
//
// Doctrine: BIT PERFECT means bits reach the DAC unaltered. The dissolve enacts that:
// chaos of bits resolves into the declaration. The wide-field shrink reads as "more
// data arriving than the auspex can resolve, focusing inward to a discrete answer";
// the deliberate overlap with the resolve phase reads as "the focus and the answer
// are simultaneous, not sequential." The persistent flicker reminds the user,
// indefinitely, that what they see is a label over a continuous stream — not a
// static glyph. Other tiers (LP, DSP, ATT) get plain text. They are not events.
// They are states.
//
// Fingerprint doctrine: ALL Random calls inside the LaunchedEffect (and the
// positionRevealStep shuffle) are seeded from trackKey — a Long derived from
// OneFilePlaybackRequest.badgeKey (= uriString.hashCode().toLong()). For local
// tracks this is a hash of the content:// URI; for network tracks it is a hash
// of the HTTP URI. Same track played twice → identical dissolve: same trim
// rhythm, same noise texture, same letter-reveal order, same flicker positions
// and intervals, same persistent-flicker pulse in Phase 5. Different tracks →
// distinct dissolve signatures. Each track has its own binary sigil.
//
// Keyed on badgeKey, never currentTrack.id (Long=0 for all network tracks), which
// would make the badge invisible after the first network track.
@Composable
private fun BitPerfectBadge(trackKey: Long?) {
    val target = "BIT PERFECT"
    val targetLen = target.length // 11
    val maxLen = 21 // Phase 0 wide-field starting width (odd → genuine center)

    // Visual state — keyed on trackKey so it resets on every track change.
    var bigText by remember(trackKey) { mutableStateOf(randomBinary(maxLen)) }
    var currentLen by remember(trackKey) { mutableStateOf(maxLen) }
    var bigAlpha by remember(trackKey) { mutableFloatStateOf(0f) }
    var resolvedCount by remember(trackKey) { mutableStateOf(0) }

    // Inverse reveal order: positionRevealStep[i] = the step at which position i
    // becomes resolved (0 = first to resolve, targetLen-1 = last). Seeded from
    // trackKey so the same track always reveals in the same letter order — each
    // track has its own dissolve fingerprint. Offset by +2 to use a distinct
    // sequence from the LaunchedEffect's rng (which is seeded from trackKey+1).
    val positionRevealStep = remember(trackKey) {
        val shuffleSeed = ((trackKey ?: 0L) xor ((trackKey ?: 0L) ushr 17)) + 2L
        val order = (0 until targetLen).shuffled(Random(shuffleSeed))
        IntArray(targetLen).also { arr ->
            order.forEachIndexed { step, pos -> arr[pos] = step }
        }
    }

    val baseStyle = MaterialTheme.typography.labelSmall

    LaunchedEffect(trackKey) {
        if (trackKey == null) return@LaunchedEffect

        // ---- Deterministic per-track RNG ----
        // Seeded from trackKey (= OneFilePlaybackRequest.badgeKey = uriString.hashCode().toLong())
        // so every Random call inside this LaunchedEffect is fully determined by the
        // track identity. Same track played twice → identical dissolve: same trim
        // rhythm, same scramble noise, same letter-reveal order (positionRevealStep
        // above), same flicker positions and timings. Different tracks → distinct
        // dissolve fingerprints. Offset +1 from the shuffle seed (+2) above so the
        // three Random instances draw from separate sequences.
        //
        // Seed mix (xor + ushr 17): spreads hash values so adjacent entries
        // don't share the same RNG stream prefix, without complex mixing.
        val seed = (trackKey xor (trackKey ushr 17)) + 1L
        val rng = Random(seed)

        // ---- Pre-roll jittered trim event times ----
        // The wide-field shrink fires 5 trim steps across shrinkEndMs. Rather than
        // spacing them mechanically via the eased curve, each step's exact firing
        // time is jittered ±jitterMs from its evenly-spaced base position. Sorted
        // after jitter so steps are always monotonically increasing. Each track's
        // shrink has a unique rhythm: one track may have a slow early stutter then
        // a burst; another may shrink almost evenly. All end at shrinkEndMs.
        val shrinkEndMs = 1400L
        val trimStepCount = 5 // (maxLen - targetLen) / 2
        val jitterMs = 70L
        val trimEventMs = LongArray(trimStepCount) { i ->
            val base = shrinkEndMs * (i + 1) / (trimStepCount + 1)
            val jitter = (rng.nextDouble() * jitterMs * 2 - jitterMs).toLong()
            (base + jitter).coerceIn(30L + i * 20L, shrinkEndMs - 30L - (trimStepCount - 1 - i) * 20L)
        }.also { it.sort() }

        // ---- Pre-roll Phase 3 flicker trigger times ----
        // Phase 3 is 1700 ms long (2500–4200); sub-windows are 567 ms each.
        // Within each sub-window we fire at offset [50, 450) ms so the flicker
        // doesn't stack on the previous one and the 70 ms flicker visibly completes.
        // Three guaranteed fires per dissolve event, per-track-unique spacing.
        val flickerTriggersMs = LongArray(3) { i ->
            val subStart = i * 567L
            subStart + 50L + (rng.nextDouble() * 400.0).toLong()
        }
        var nextFlickerIndex = 0
        var flickerActive = false
        var flickerEndNanos = 0L

        // Phase 5: persistent reduced-rate flicker. Set on first entry to
        // Phase 5 (or on any flicker fire) to schedule the next flicker
        // 2.5–5 s out. 0 means "schedule on next entry."
        var nextIdleFlickerNanos = 0L

        val startNanos = withFrameNanos { it }
        var lastScrambleNanos = startNanos

        while (true) {
            val now = withFrameNanos { it }
            val ms = (now - startNanos) / 1_000_000L

            // ---- Continuous shrink track ----
            // Runs from 0 to shrinkEndMs, independent of the phase-state machine.
            // Fires trim events at the pre-rolled jittered times — each track's
            // shrink has its own rhythm. currentLen always stays odd (parity of
            // targetLen), so the outer padding always splits symmetrically.
            if (ms < shrinkEndMs) {
                val completedSteps = trimEventMs.count { ms >= it }
                currentLen = maxLen - 2 * completedSteps
            } else if (currentLen != targetLen) {
                currentLen = targetLen
            }

            // Drive the scramble at ~25 Hz (every 40 ms). Once all positions are
            // resolved, leave bigText alone — Phase 3's flicker logic owns it.
            // All Random calls use rng so the exact noise texture is per-track-unique.
            if (now - lastScrambleNanos >= 40_000_000L) {
                if (resolvedCount < targetLen) {
                    if (ms < 200L) {
                        // Phase 0: pure random binary at currentLen width.
                        // No target lock yet — the chars are just bits.
                        val len = currentLen
                        val sb = StringBuilder(len)
                        repeat(len) { sb.append(if (rng.nextBoolean()) '1' else '0') }
                        bigText = sb.toString()
                    } else {
                        // Phase 1+: target-shaped scramble. Inner targetLen positions
                        // are keyed to the reveal slots; outer chars (only present
                        // while the shrink is still running) are random bits and
                        // burn off as the shrink trims them away.
                        val outer = (currentLen - targetLen) / 2
                        val sb = StringBuilder(currentLen)
                        repeat(outer) { sb.append(if (rng.nextBoolean()) '1' else '0') }
                        for (i in 0 until targetLen) {
                            if (positionRevealStep[i] < resolvedCount) {
                                sb.append(target[i])
                            } else {
                                sb.append(if (rng.nextBoolean()) '1' else '0')
                            }
                        }
                        repeat(outer) { sb.append(if (rng.nextBoolean()) '1' else '0') }
                        bigText = sb.toString()
                    }
                }
                lastScrambleNanos = now
            }

            when {
                ms < 200L -> {
                    // Phase 0: pure-random scramble at maxLen width; alpha rises
                    // 0→1 over the first 200 ms so the chaos fades in. The shrink
                    // track above is still essentially at maxLen during this window.
                    bigAlpha = (ms / 200f).coerceIn(0f, 1f)
                }
                ms < 1000L -> {
                    // Phase 1: target-shaped scramble. Inner 11 slots are keyed to
                    // reveal positions but still all random bits; outer chars are
                    // burning off as the shrink track trims them.
                    bigAlpha = 1f
                }
                ms < 2500L -> {
                    // Phase 2: 11 positions resolve in random order over 1500 ms.
                    // Begins ~400 ms BEFORE the shrink finishes — outer trim and
                    // inner reveal overlap visually for the first ~400 ms of resolve.
                    bigAlpha = 1f
                    val p = ((ms - 1000L) / 1500f).coerceIn(0f, 1f)
                    resolvedCount = (targetLen * p).toInt().coerceAtMost(targetLen)
                }
                ms < 4200L -> {
                    // Phase 3: locked text holds; three jittered flickers fire.
                    bigAlpha = 1f
                    if (resolvedCount < targetLen) {
                        resolvedCount = targetLen
                        bigText = target
                    }

                    val phaseMs = ms - 2500L
                    if (!flickerActive &&
                        nextFlickerIndex < 3 &&
                        phaseMs >= flickerTriggersMs[nextFlickerIndex]
                    ) {
                        // Pick a random non-space position. Walk forward until we
                        // land on a letter — guaranteed to terminate since target
                        // has exactly one space.
                        var pos = rng.nextInt(targetLen)
                        while (target[pos] == ' ') pos = (pos + 1) % targetLen
                        val sb = StringBuilder(target)
                        sb[pos] = if (rng.nextBoolean()) '1' else '0'
                        bigText = sb.toString()
                        flickerActive = true
                        flickerEndNanos = now + 70_000_000L
                        nextFlickerIndex++
                    } else if (flickerActive && now >= flickerEndNanos) {
                        bigText = target
                        flickerActive = false
                    }
                }
                ms < 5000L -> {
                    // Phase 4: brief silent dwell — locked text rests for ~800 ms
                    // before the persistent flicker engages. Ends any Phase 3
                    // flicker still in progress (handles the case where the
                    // last sub-window's flicker straddles the 4200 ms boundary).
                    bigAlpha = 1f
                    if (flickerActive && now >= flickerEndNanos) {
                        bigText = target
                        flickerActive = false
                    }
                }
                else -> {
                    // Phase 5: persistent reduced-rate flicker. One 70 ms single-
                    // position flicker every 2.5–5 s (random interval). Runs as long
                    // as the badge is mounted; the frame loop never exits.
                    // Interval and position are seeded from rng, so each track has
                    // its own persistent flicker pulse rhythm.
                    bigAlpha = 1f
                    if (nextIdleFlickerNanos == 0L) {
                        nextIdleFlickerNanos = now +
                            2_500_000_000L + (rng.nextDouble() * 2_500_000_000L).toLong()
                    }
                    if (flickerActive && now >= flickerEndNanos) {
                        bigText = target
                        flickerActive = false
                    }
                    if (!flickerActive && now >= nextIdleFlickerNanos) {
                        var pos = rng.nextInt(targetLen)
                        while (target[pos] == ' ') pos = (pos + 1) % targetLen
                        val sb = StringBuilder(target)
                        sb[pos] = if (rng.nextBoolean()) '1' else '0'
                        bigText = sb.toString()
                        flickerActive = true
                        flickerEndNanos = now + 70_000_000L
                        nextIdleFlickerNanos = now +
                            2_500_000_000L + (rng.nextDouble() * 2_500_000_000L).toLong()
                    }
                }
            }
        }
    }

    // Pin width to "BIT PERFECT" labelSmall monospace via an invisible anchor Text.
    Box(contentAlignment = Alignment.Center) {
        // Width anchor — never visible, never animates.
        Text(
            target,
            style = baseStyle,
            fontFamily = FontFamily.Monospace,
            color = Color.Transparent,
        )

        // Animated text: binary scramble that resolves into BIT PERFECT.
        // Always rendered; alpha is GPU-blended via graphicsLayer so the gate is free.
        Text(
            bigText,
            style = baseStyle,
            fontFamily = FontFamily.Monospace,
            color = BadgeBitPerfect,
            modifier = Modifier.graphicsLayer { alpha = bigAlpha },
        )
    }
}

private fun randomBinary(length: Int): String {
    val sb = StringBuilder(length)
    repeat(length) { sb.append(if (Random.nextBoolean()) '1' else '0') }
    return sb.toString()
}

// ---- Slider ----

/**
 * Pure seek-anchor release predicate, shared by BOTH of its
 * consumers, [ElegantSlider]'s production release clause (through
 * `SeekDisplayState.releaseAnchorIfSettled`) and the verse's seek hold (`VerseSeekHold`, reading
 * the hoisted record, zero escape off), and by its unit-test witness
 * (`ElegantSliderSeekAnchorTest`, truth-table on this predicate; the discriminator source and
 * this call site's wiring are pinned separately by
 * `PlaybackViewModelHasCoherenceGateZeroTest`) so they can never silently drift apart.
 *
 * @param progress engine-reported playback fraction (0f..1f).
 * @param anchor the pinned seek-target fraction (`seekAnchorProgress`); caller guarantees
 *   `anchor >= 0f` (an unset anchor is [SeekDisplayState.ANCHOR_UNSET] and is never passed here).
 * @param hasCoherenceGateZero true on the USB path (the generation-coherence gate's
 *   §TR6(b) sustained zero justifies the `progress < 0.005f` escape); false on
 *   Heretical/Penitent (no such gate — a near-zero reading there is the seek-via-restart
 *   teardown's transient, spurious zero, not convergence).
 * @return true iff the anchor should release (fall back to live `progress`).
 */
internal fun shouldReleaseAnchor(progress: Float, anchor: Float, hasCoherenceGateZero: Boolean): Boolean =
    (progress - anchor).absoluteValue < 0.005f || (hasCoherenceGateZero && progress < 0.005f)

/** The least HSL lightness the seek bar gives the thread's colour, so a dark cover's fill still reads. */
private const val SEEK_THREAD_MIN_LIGHTNESS = 0.62

/** The seek bar's colour change on a new cover, ms. */
private const val SEEK_COVER_EASE_MS = 900

/** [r], [g], [b] (0..255) as a colour of at least [SEEK_THREAD_MIN_LIGHTNESS] lightness; [hsl] is scratch. */
private fun liftedSeekColour(r: Int, g: Int, b: Int, hsl: DoubleArray): Color {
    LuminousPalette.rgbToHsl(r, g, b, hsl)
    if (hsl[2] >= SEEK_THREAD_MIN_LIGHTNESS) return Color(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    val rgb = LuminousPalette.hslToRgb(hsl[0], hsl[1], SEEK_THREAD_MIN_LIGHTNESS)
    return Color(rgb[0].coerceIn(0, 255), rgb[1].coerceIn(0, 255), rgb[2].coerceIn(0, 255))
}

/**
 * The seek bar. Its tick and fill take the cover's colour (the Luminous thread's), lifted for legibility: [coverColours]
 * eased in on a track change, and in Luminous the thread's live colour ([threadLight], blended in by [threadBlend]).
 * The unplayed hairline stays neutral.
 */
@Composable
private fun ElegantSlider(positionMs: Long, durationMs: Long,
    seekDisplay: SeekDisplayState,
    modifier: Modifier = Modifier,
    onSeekMs: (Long) -> Unit, seekEnabled: Boolean = true, scopeLabel: String? = null,
    isCollapsed: Boolean = false,
    hasCoherenceGateZero: Boolean = true,
    onScrubStateChanged: (isDragging: Boolean, direction: Float) -> Unit = { _, _ -> },
    onTapSeek: (direction: Float) -> Unit = {},
    onTimestampToggle: () -> Unit = {},
    coverColours: IntArray? = null,
    threadLight: LuminousLight? = null,
    threadBlend: () -> Float = { 0f },
    // A factor on the queue scope label's colour alpha, read in the label's own composition scope: the label yields to the chevron that sits
    // under the seek bar between the two times, so the screen passes `1 - chevronAlpha` while that chevron shows.
    scopeLabelAlphaFactor: () -> Float = { 1f }) {
    val voxDims = LocalVoxDimensions.current
    val budget = LocalNowPlayingBudget.current
    val threadHsl = remember { DoubleArray(3) }
    val coverLo = coverColours?.let { (it[0] shl 16) or (it[1] shl 8) or it[2] }
    val coverTarget = remember(coverLo) {
        if (coverLo == null) WarmWhiteAccent
        else liftedSeekColour((coverLo shr 16) and 0xFF, (coverLo shr 8) and 0xFF, coverLo and 0xFF, DoubleArray(3))
    }
    val coverTint = animateColorAsState(
        targetValue = coverTarget,
        animationSpec = if (rememberReduceMotion()) snap() else tween(SEEK_COVER_EASE_MS),
        label = "seekCoverTint",
    )
    val view = LocalView.current
    val progress = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f

    // Seek anchor — holds displayed position at seek target until engine catches up.
    // Prevents the flash where stale engine snapshot briefly shows the old position
    // between seek dispatch and pacing loop processing (~10-100ms race window).
    // isDragging / dragProgress / seekAnchorProgress
    // live in the hoisted [SeekDisplayState]; the read below precedes the release clause.
    val displayProgress = seekDisplay.displayProgress(progress)

    // Clear seek anchor once engine position converges to the anchor target,
    // OR — on the USB path only — when the generation-coherence gate forces
    // `_positionMs = 0L` during the §TR6(b) incoherence window (fast post-track-change
    // seek). Without the `progress < 0.005f` escape, a seek tapped inside that window
    // leaves the anchor locked at the tapped fraction forever — `progress` is pinned to 0
    // by `PlaybackViewModel`'s `!coherent` branch, so `|progress - anchor|` can never
    // satisfy the 0.005f tolerance until playback naturally reaches the tapped fraction.
    // Briefly showing position 0 during the incoherence window matches existing T14
    // documented behaviour; the seekbar tracks correctly once the gen gate opens.
    //
    // The `progress < 0.005f` escape exists ONLY to
    // unwedge the anchor from the USB generation-coherence gate's INTENTIONAL, SUSTAINED
    // zero (§TR6(b)) — it has no justification anywhere else. The Heretical/Penitent road
    // has no coherence gate; its seek is a session-restart (`HereticalLifecycleManager
    // .seekTo`) whose teardown→rebuild window emits a TRANSIENT, spurious `positionMs = 0`
    // that this escape would misread as "converged to 0," releasing the anchor one frame
    // early and flashing 0:00 before the rebuilt session reports the true seeked position.
    // `hasCoherenceGateZero` (default `true`, USB-equivalent) gates this term: USB passes
    // `true` (the sustained zero still unwedges the
    // anchor); Heretical/Penitent passes `false`, suppressing the escape so the anchor holds
    // through the transient teardown zero until the rebuilt session's absolute position
    // (D7 `seekBaseFrames`) converges via the primary `|progress - anchor| < 0.005f` term.
    seekDisplay.releaseAnchorIfSettled(progress, hasCoherenceGateZero)

    Column(modifier = modifier.fillMaxWidth()) {
        // Touch envelope: the seek Box is `budget.scrubberHeight` tall (40dp full size,
        // 24dp at the Tier-2 floor and at the tablet-landscape Lever A scale). The
        // scrubber is a full-width continuous control, exempt from the 48dp point-target
        // floor (Geometric Canon footnote ²), so no minimumInteractiveComponentSize() is
        // applied. Compose itself still widens touch hit-testing on a sub-48dp pointer
        // node to the minimum touch target when no sibling is hit directly
        // (NodeCoordinator.hitTest → hitNear, compose-ui 1.10.5) — witnessed on VoxTablet
        // 1280×800, gesture nav, at the shipped 24dp box:
        // the seek node reports 48dp bounds around the 24dp box; horizontal
        // drags seek across ~42dp of it, the top ~6dp going to the pager sibling that is
        // hit directly there. That widening is a framework default, not a guarantee this
        // code relies on. In LUMINOUS the lower stage zone, a later sibling, yields this ring while the
        // controls are up.
        Box(modifier = Modifier
            .fillMaxWidth()
            .height(budget.scrubberHeight)
            .then(if (seekEnabled) Modifier
                .pointerInput(durationMs) {
                    // A track change mid-drag changes `durationMs` and restarts this block; the detector calls neither
                    // `onDragEnd` nor `onDragCancel` when its coroutine is cancelled (compose foundation 1.10.5), which would leave
                    // the drag, `onScrubStateChanged(true, ...)` and everything keyed on it (the controls' hold, the cog's scrub)
                    // latched until the next completed scrub. So a drag that is live when the coroutine ends is cancelled here
                    // (the framework's own `detectDragGesturesAfterLongPress` pattern): no seek, the cancellation is rethrown.
                    var dragLive = false
                    try {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                dragLive = true
                                seekDisplay.beginDrag((offset.x / size.width).coerceIn(0f, 1f))
                                onScrubStateChanged(true, 0f)
                            },
                            onDragEnd = {
                                dragLive = false
                                val seekFraction = seekDisplay.dragProgress
                                seekDisplay.pinAnchor(seekFraction)
                                onSeekMs((seekFraction * durationMs).toLong())
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                seekDisplay.endDrag()
                                onScrubStateChanged(false, 0f)
                            },
                            onDragCancel = {
                                dragLive = false
                                seekDisplay.endDrag()
                                onScrubStateChanged(false, 0f)
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val dir = seekDisplay.dragTo((change.position.x / size.width).coerceIn(0f, 1f))
                                onScrubStateChanged(true, dir)
                            },
                        )
                    } finally {
                        if (dragLive) {
                            dragLive = false
                            seekDisplay.endDrag()
                            onScrubStateChanged(false, 0f)
                        }
                    }
                }
                .pointerInput(durationMs) {
                    detectTapGestures { offset ->
                        val fraction = (offset.x / size.width).coerceIn(0f, 1f)
                        val tapDir = when {
                            fraction > displayProgress + 0.01f -> 1f
                            fraction < displayProgress - 0.01f -> -1f
                            else -> 0f
                        }
                        seekDisplay.pinAnchor(fraction)
                        onSeekMs((fraction * durationMs).toLong())
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onTapSeek(tapDir)
                    }
                }
            else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            // Hairline track, fill from the start to the displayed position, and the tick.
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Read here, in the draw phase: the light's tick is bumped every frame, so the colour drifting toward a new
                // cover redraws this canvas without recomposing it.
                val cover = coverTint.value
                val fillColor = if (threadLight == null) {
                    cover
                } else {
                    threadLight.tick.intValue
                    val thread = threadLight.colours.mix(0f, 1f)
                    val lit = liftedSeekColour((thread shr 16) and 0xFF, (thread shr 8) and 0xFF, thread and 0xFF, threadHsl)
                    lerpColor(cover, lit, threadBlend().coerceIn(0f, 1f))
                }
                drawHairlineSlider(
                    fraction = displayProgress,
                    origin = 0f,
                    color = fillColor,
                    tickHeight = HairlineTickHeight,
                    dimmed = !seekEnabled,
                )
            }
        }

        Spacer(modifier = Modifier.height(TIMES_ROW_GAP_DP.dp))

        var showTotalDuration by remember { mutableStateOf(false) }
        val displayMs = seekDisplay.displayMs(positionMs, durationMs)
        val remainingMs = durationMs - displayMs
        val timestampAlpha by animateFloatAsState(
            targetValue = if (isCollapsed) 0f else 1f,
            animationSpec = tween(300, easing = EaseInOutCubic),
            label = "timestampAlpha",
        )
        Box(modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .graphicsLayer { alpha = timestampAlpha }
            .then(
                if (isCollapsed) Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(pass = PointerEventPass.Initial)
                            .changes.forEach { it.consume() }
                    }
                } else Modifier
            )
            .semantics { if (isCollapsed) disabled() }
        ) {
            // Timestamps at edges — independent of scope label.
            Text(text = if (durationMs > 0) formatTrackDuration(displayMs) else "--:--",
                style = nowPlayingTimesStyle(MaterialTheme.typography), color = DimWhite,
                modifier = Modifier.align(Alignment.CenterStart))
            val rightText = if (durationMs > 0) {
                if (showTotalDuration) formatTrackDuration(durationMs)
                else "−${formatTrackDuration(remainingMs.coerceAtLeast(0L))}"
            } else "--:--"
            Text(text = rightText,
                style = nowPlayingTimesStyle(MaterialTheme.typography), color = DimWhite,
                modifier = Modifier.align(Alignment.CenterEnd)
                    .clickable {
                        showTotalDuration = !showTotalDuration
                        onTimestampToggle()
                    })

            // Queue scope label — absolutely centered, independent of timestamp width.
            if (scopeLabel != null) {
                QueueScopeLabel(
                    scopeLabel = scopeLabel,
                    alphaFactor = scopeLabelAlphaFactor,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}

/**
 * The seek bar's queue scope label. It fades in once on appearance or change, then is static; its colour alpha is that
 * fade times [alphaFactor] (the screen's yield to the chevron), so the fade needs no layer of its own. The factor is read
 * in this composable's scope alone, so only the label recomposes while it moves.
 */
@Composable
private fun QueueScopeLabel(scopeLabel: String, alphaFactor: () -> Float, modifier: Modifier = Modifier) {
    var scopeAlpha by remember(scopeLabel) { mutableFloatStateOf(0f) }
    val animatedAlpha by animateFloatAsState(
        targetValue = scopeAlpha,
        animationSpec = tween(800, easing = EaseInOutCubic),
        label = "scopeFade",
    )
    LaunchedEffect(scopeLabel) { scopeAlpha = 1f }
    Text(
        text = "·  $scopeLabel  ·",
        style = MaterialTheme.typography.bodySmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
            fontSize = 11.sp,
        ),
        color = DimWhite.copy(alpha = animatedAlpha * alphaFactor().coerceIn(0f, 1f)),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(horizontal = 44.dp),
    )
}

// ---- Transport Controls ----

@Composable
private fun TransportControls(isPlaying: Boolean, shuffleOn: Boolean, repeatMode: String,
    transitionActivity: TransitionActivityState,
    isScrubbing: Boolean = false, scrubDirection: Float = 0f,
    tapSeekDirection: Float = 0f, tapSeekTrigger: Int = 0,
    progressFraction: Float = 0f,
    currentTrackKey: String? = null,
    isSessionActive: Boolean = false,
    isCollapsed: Boolean = false,
    vowHeld: Boolean = false,
    /**
     * True while a session start attempt
     * is in flight ([PlaybackViewModel.isSessionStarting]): the tap→sound window,
     * up to several seconds against a slow network server. Renders the Kept Vow
     * glow (same visual grammar — the surface visibly works) while the play icon
     * stays the play glyph, and dims the skip affordances (whose handlers no-op while
     * `!isSessionActive`; the dim makes the no-op honest instead of silent).
     */
    sessionStarting: Boolean = false,
    /**
     * True while a seek on a range-unsupported
     * network stream is settling (position frozen while the stream re-covers
     * ground). Holds the same glow grammar; no other affordance change.
     */
    seekSettling: Boolean = false,
    /**
     * True while the active
     * session's producer is starved mid-play ([PlaybackViewModel.isStreamStalled]):
     * a network hiccup has drained the decode ring, the position is frozen, and
     * the Engine is holding (widened network starvation ceiling + bounded
     * reconnect underneath). Renders the same Kept Vow glow — the FOURTH driver
     * of the one-glow grammar, lawful for causally-disjoint
     * working states. No spinner, no text; no other affordance change.
     */
    streamStalled: Boolean = false,
    /**
     * Current BP-completion streak count. Drives the Kindled Cog fill color
     * via [quantizeBpStreakToNotch] + [lerpColor].
     *
     * Sourced from `SanctumWriter.bpStreakCurrentFlow` via
     * `PlaybackViewModel.bpStreakCurrent`; the writer's read-side flow is
     * recomputed via `computeCurrentBpStreak` whenever a new `axis='session'`
     * row is inserted.
     */
    bpStreakCount: Int = 0,
    /**
     * True when the bit-perfect path is active (reward-eligible); false suppresses the
     * Kindled Cog glow — heresy earns no reward. Drives a graceful fade-to-cool when the
     * listener switches to the HERETICAL policy, rather than a hard cut.
     */
    bpStreakActive: Boolean = true,
    onPlayPause: () -> Unit, onSkipNext: () -> Unit, onSkipPrevious: () -> Unit,
    onShuffleToggle: () -> Unit, onRepeatToggle: () -> Unit) {

    // The cog's turning foundation, hoisted:
    // the Steady Flame's speed multiplier, the velocity ramp (a 300 ms wind-up, a linear brake), the angle, the
    // sparks, the scrub jerk, the tap-seek whip, the heat and the wisps all live in ONE holder
    // (`ui/components/TurningKinematics.kt`) that the Luminous stage also drives, with its own values. The cog runs its
    // effects on the frame clock while playing, a fixed delay(16) / 0.016 s step while pausing. This
    // site keeps the drawing. The Steady Flame's glow (below) stays here: it is a draw concern, not turning.
    val cog = rememberCogKinematics(
        isPlaying = isPlaying,
        transitionActivity = transitionActivity,
        isScrubbing = isScrubbing,
        scrubDirection = scrubDirection,
        tapSeekDirection = tapSeekDirection,
        tapSeekTrigger = tapSeekTrigger,
        isCollapsed = isCollapsed,
    )
    val glowAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = when (transitionActivity) {
            TransitionActivityState.INACTIVE -> 0f
            TransitionActivityState.PREWARMING -> 0.8f
            TransitionActivityState.SWAP_ARMED -> 0.8f
            TransitionActivityState.TRANSPORT_CYCLE_PENDING -> 0.4f
        },
        animationSpec = androidx.compose.animation.core.tween(800,
            easing = androidx.compose.animation.core.EaseInOut),
        label = "cogGlow",
    )
    val glowColor = when (transitionActivity) {
        TransitionActivityState.TRANSPORT_CYCLE_PENDING -> DimWhite
        else -> WarmWhiteAccent
    }


    // ---- Progress ring ----
    val progressSweep = progressFraction * 360f
    var windBackActive by remember { mutableStateOf(false) }
    val windBackAnim = remember { Animatable(0f) }
    var hasHadTrack by remember { mutableStateOf(false) }
    // Retains the last meaningful sweep — survives position resets on track change.
    // Only updated when sweep is non-trivial (> 1 degree) and not winding back.
    // When currentTrackKey changes, progressSweep may already be ~0 for the new track;
    // this value preserves where the previous track's arc ended.
    var lastNonZeroSweep by remember { mutableFloatStateOf(0f) }
    if (!windBackActive && progressSweep > 1f) {
        lastNonZeroSweep = progressSweep
    }

    val displaySweep = if (windBackActive) windBackAnim.value else progressSweep

    // Interrupt wind-back if new track has started playing
    if (windBackActive && progressSweep > 5f) {
        windBackActive = false
    }

    // Wind-back on track identity change (tachometer settling).
    // Keyed on currentTrackKey, not currentTrackId (Long=0 for all network tracks).
    // currentTrackKey (URI-based) is unique per track for both local and network sources.
    LaunchedEffect(currentTrackKey) {
        if (!hasHadTrack) {
            if (currentTrackKey != null) hasHadTrack = true
            return@LaunchedEffect
        }
        if (lastNonZeroSweep < 1f) return@LaunchedEffect
        windBackAnim.snapTo(lastNonZeroSweep)
        windBackActive = true
        windBackAnim.animateTo(0f, tween(200, easing = FastOutSlowInEasing))
        windBackActive = false
    }

    // Wind-back on session deactivation (engine shutdown)
    LaunchedEffect(isSessionActive) {
        if (!isSessionActive && hasHadTrack && !windBackActive) {
            if (lastNonZeroSweep < 1f) return@LaunchedEffect
            windBackAnim.snapTo(lastNonZeroSweep)
            windBackActive = true
            windBackAnim.animateTo(0f, tween(200, easing = FastOutSlowInEasing))
            windBackActive = false
        }
    }

    val voxDims = LocalVoxDimensions.current
    val budget = LocalNowPlayingBudget.current
    val view = LocalView.current
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        // No Modifier.size() on IconButton — its internal minimumInteractiveComponentSize()
        // enforces the 48dp touch target floor (§II.5). Visual size is voxDims.skipIconSize.
        IconButton(onClick = onShuffleToggle) {
            Icon(ImageVector.vectorResource(R.drawable.ic_transport_shuffle), "Shuffle",
                tint = if (shuffleOn) WarmWhiteAccent else SoftWhite.copy(alpha = 0.35f),
                modifier = Modifier.size(voxDims.skipIconSize))
        }
        IconButton(onClick = {
            // While a start is in flight the skip handlers no-op
            // (screen-level `isSessionActive` gate) — suppress the haptic too, so
            // the button does not confirm an action it will not perform.
            if (!sessionStarting) {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                onSkipPrevious()
            }
        }) {
            Icon(ImageVector.vectorResource(R.drawable.ic_transport_skip_previous), "Previous",
                // Dimmed while starting — matches the established
                // disabled-tint idiom (shuffle/repeat inactive arms in this Row).
                tint = if (sessionStarting) SoftWhite.copy(alpha = 0.35f) else WarmWhiteAccent,
                modifier = Modifier.size(voxDims.skipIconSize))
        }
        Box(
            modifier = Modifier.size(budget.playButtonSize),
            contentAlignment = Alignment.Center,
        ) {
            // Kept Vow glow — warm-white halo while the engine holds the user's play press.
            // Rendered FIRST (behind Steady Flame and all other layers) so it does not
            // interfere with click handling on the inner play button.
            // The same glow carries four truths — the engine holds
            // a play vow, a session start is in flight (tap→sound window), a seek is
            // settling on a range-unsupported stream, or the stream has stalled
            // mid-play (producer starved; the Engine is holding). One affordance
            // class ("the Engine is working on your intent"), per the Kept Vow
            // visual grammar — no spinner.
            HeldVowGlow(
                vowHeld = vowHeld || sessionStarting || seekSettling || streamStalled,
                modifier = Modifier.size(budget.playButtonSize),
            )
            // The Steady Flame — transition glow. Gated on !isCollapsed to prevent
            // phantom glow appearing on expand after a transition while collapsed.
            Canvas(modifier = Modifier.size(budget.playButtonSize)) {
                if (glowAlpha > 0f && !isCollapsed) {
                    val center = this.center
                    val outerRadius = size.minDimension / 2f
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to glowColor.copy(alpha = glowAlpha),
                            0.4f to glowColor.copy(alpha = glowAlpha * 0.5f),
                            1f to Color.Transparent,
                            center = center, radius = outerRadius,
                        ),
                        radius = outerRadius, center = center,
                    )
                }
            }
            // Heat glow — amber to orange-red, driven by sustained scrub abuse.
            // Suppressed during transitions and while collapsed (no phantom glow on expand).
            Canvas(modifier = Modifier.size(budget.playButtonSize)) {
                val h = cog.heat
                if (h > 0.01f && transitionActivity == TransitionActivityState.INACTIVE && !isCollapsed) {
                    val heatColor = Color(
                        red = lerp(WarmWhiteAccent.red, 1f, h),
                        green = lerp(WarmWhiteAccent.green, 0.34f, h),
                        blue = lerp(WarmWhiteAccent.blue, 0f, h),
                        alpha = 1f,
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to heatColor.copy(alpha = h * 0.85f),
                            0.5f to heatColor.copy(alpha = h * 0.35f),
                            1f to Color.Transparent,
                            center = center, radius = size.minDimension / 2f,
                        ),
                        radius = size.minDimension / 2f,
                    )
                }
            }
            // Kindled Cog brightness — gated on bit-perfect eligibility (heresy earns no glow).
            // When bpStreakActive flips false (HERETICAL active), the notch target falls to 0 and
            // the cog+corona FADE to cool stone over 700ms rather than hard-cutting. Derived live
            // from the active pipeline type (no latch/reset event) per the derive-don't-latch
            // doctrine. Declared here (ahead of the corona Canvas) because both the corona and the
            // cog tooth fill below read kindleNotchAnim.
            val kindleTargetNotch = (if (bpStreakActive) quantizeBpStreakToNotch(bpStreakCount) else 0).toFloat()
            val kindleNotchAnim by androidx.compose.animation.core.animateFloatAsState(
                targetValue = kindleTargetNotch,
                animationSpec = androidx.compose.animation.core.tween(700,
                    easing = androidx.compose.animation.core.EaseInOut),
                label = "kindleFade",
            )
            // Kindle corona — the reward for a sustained BP streak, rendered HERE (behind the
            // cog, ahead of the heat glow) so it BACKLIGHTS the cog rather than gilding it.
            // A radial gold bloom emitted from the central play circle; the cog draws on top as
            // a silhouette rimmed by this light. Same radial-glow idiom as Steady Flame / Heat
            // above, driven by the same kindleNotchAnim (0..8) so it fades gracefully to nothing
            // under heresy.
            Canvas(modifier = Modifier.size(budget.playButtonSize)) {
                val kindle = kindleNotchAnim / 8f          // 0f..1f
                if (kindle > 0.01f) {
                    val center = this.center
                    // Bloom grows slightly with the streak so it reads as spreading light,
                    // not just a brightening disc.
                    val radius = size.minDimension / 2f * (0.86f + 0.39f * kindle)
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to KindledApex.copy(alpha = kindle * 0.51f),
                            0.45f to KindledApex.copy(alpha = kindle * 0.26f),
                            1f to Color.Transparent,
                            center = center, radius = radius,
                        ),
                        radius = radius, center = center,
                    )
                }
            }
            // Inner ring — faint structural detail
            Box(modifier = Modifier
                .size(budget.innerRingSize)
                .border(1.dp, WarmWhiteAccent.copy(alpha = 0.15f), CircleShape))
            // Cog ornament — 12 teeth between inner ring and halo field.
            // Path is built once on first draw and cached — only rotation changes per frame.
            val cogPath = remember { Path() }
            val cogPathInit = remember { booleanArrayOf(false) }
            Canvas(modifier = Modifier.size(budget.cogOrnamentSize)) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val outerR = size.minDimension / 2f       // tooth tip
                val innerR = outerR * 0.88f                // tooth root
                // Kindled Cog tooth fill — interpolated from cool stone (Steady Flame base,
                // notch 0) toward only a FAINT KindledApex rim (notch 8 apex, alpha 0.13f).
                // The reward proper lives in the Kindle corona BEHIND the cog (see above),
                // not in the tooth fill: the teeth stay near cool stone and take just enough
                // warmth at apex to catch the backlight as a silhouette edge — not enough to
                // read as "gears turning gold" (a stronger rim
                // would read as gilding rather than glow).
                // 8-notch quantization maps the BP-streak count to a discrete visual step;
                // lerpColor is [androidx.compose.ui.graphics.lerp]. Kept policy-gated via
                // kindleNotchAnim so the rim fades to cool under heresy in lockstep with the
                // corona (derive-don't-latch).
                // KindledApex (0xFFE8A000) is the achievement-gold token — distinct from
                // BadgeBitPerfect (fidelity-state) per registry.C1.
                val kindleCoolStone = WarmWhiteAccent.copy(alpha = 0.10f)
                val kindleRim = KindledApex.copy(alpha = 0.13f)
                val cogColor = lerpColor(kindleCoolStone, kindleRim, kindleNotchAnim / 8.0f)

                if (!cogPathInit[0]) {
                    val teeth = 12
                    val toothArc = Math.PI.toFloat() * 2f / teeth
                    val halfTooth = toothArc * 0.35f           // tooth width
                    for (i in 0 until teeth) {
                        val angle = i * toothArc
                        val r0a = angle - halfTooth
                        val t0a = angle - halfTooth * 0.6f
                        val t0b = angle + halfTooth * 0.6f
                        val r0b = angle + halfTooth
                        if (i == 0) {
                            cogPath.moveTo(cx + innerR * cos(r0a), cy + innerR * sin(r0a))
                        } else {
                            cogPath.lineTo(cx + innerR * cos(r0a), cy + innerR * sin(r0a))
                        }
                        cogPath.lineTo(cx + outerR * cos(t0a), cy + outerR * sin(t0a))
                        cogPath.lineTo(cx + outerR * cos(t0b), cy + outerR * sin(t0b))
                        cogPath.lineTo(cx + innerR * cos(r0b), cy + innerR * sin(r0b))
                    }
                    cogPath.close()
                    cogPathInit[0] = true
                }

                rotate(cog.angle, pivot = center) {
                    drawPath(cogPath, cogColor)
                    // Inner bore circle
                    drawCircle(Color.Black, radius = innerR * 0.92f, center = center)
                }
            }
            // Spark overlay — always-present Canvas. sparkFrame read INSIDE the
            // draw scope triggers direct draw invalidation (bypasses composition).
            Canvas(modifier = Modifier.size(budget.playButtonSize)) {
                @Suppress("UNUSED_VARIABLE") val frame = cog.sparkFrame.value
                val cx = size.width / 2f
                val cy = size.height / 2f
                for (i in 0 until cog.sparks.size) {
                    val s = cog.sparks[i]
                    val alpha = (s.life * s.life).coerceIn(0f, 1f)
                    drawCircle(
                        color = WarmWhiteAccent.copy(alpha = alpha),
                        radius = s.size,
                        center = Offset(cx + s.x, cy + s.y),
                    )
                    drawCircle(
                        color = WarmWhiteAccent.copy(alpha = alpha * 0.3f),
                        radius = s.size * 3f,
                        center = Offset(cx + s.x, cy + s.y),
                    )
                }
            }
            // Wisp overlay — thin smoke tendrils rising from overheated cog.
            // Fades quadratically; grows slightly as it rises. Clips at box edge
            // but wisps are near-transparent before reaching it.
            Canvas(modifier = Modifier.size(budget.playButtonSize)) {
                @Suppress("UNUSED_VARIABLE") val frame = cog.wispFrame.value
                val cx = size.width / 2f
                val cy = size.height / 2f
                for (w in cog.wisps) {
                    val progress = w.age / w.maxAge
                    val alpha = ((1f - progress) * (1f - progress) * 0.42f).coerceIn(0f, 1f)
                    if (alpha < 0.01f) continue
                    val lateral = sin(w.age * 2.8f + w.phase) * cog.wispLateralAmpPx
                    val radius = (1.5f + progress * 4.5f).dp.toPx()
                    drawCircle(
                        color = Color(0xFFCCCCCC).copy(alpha = alpha),
                        radius = radius,
                        center = Offset(cx + w.x + lateral, cy + w.y),
                    )
                }
            }
            // Progress ring — fixed arc around play button, 12 o'clock origin.
            // No co-rotation with cog — stationary gauge, not a mechanism part.
            Canvas(modifier = Modifier.size(budget.progressRingSize)) {
                val sweep = displaySweep
                if (sweep > 0.1f) {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val ringRadius = size.minDimension / 2f - 0.5.dp.toPx()
                    drawArc(
                        color = WarmWhiteAccent.copy(alpha = 0.40f),
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = Offset(cx - ringRadius, cy - ringRadius),
                        size = Size(ringRadius * 2f, ringRadius * 2f),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }
            }
            // Button body — 2dp inset from inner ring for the hairline gap
            Box(
                modifier = Modifier
                    .size(budget.innerRingSize - 2.dp)
                    .background(WarmWhiteAccent.copy(alpha = 0.12f), CircleShape)
                    .clip(CircleShape)
                    .clickable {
                        // Same STARTING treatment as the skip siblings — the
                        // engine no-ops togglePlayPause during a session start,
                        // so the surface must not pretend otherwise (no CONFIRM
                        // haptic for a dispatch that does nothing).
                        if (!sessionStarting) {
                            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                            onPlayPause()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(ImageVector.vectorResource(if (isPlaying) R.drawable.ic_transport_pause else R.drawable.ic_transport_play),
                    if (isPlaying) "Pause" else "Play",
                    tint = if (sessionStarting) SoftWhite.copy(alpha = 0.35f) else WarmWhiteAccent,
                    modifier = Modifier.size(budget.playIconSize))
            }
        }
        IconButton(onClick = {
            // See the SkipPrevious sibling above.
            if (!sessionStarting) {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                onSkipNext()
            }
        }) {
            Icon(ImageVector.vectorResource(R.drawable.ic_transport_skip_next), "Next",
                tint = if (sessionStarting) SoftWhite.copy(alpha = 0.35f) else WarmWhiteAccent,
                modifier = Modifier.size(voxDims.skipIconSize))
        }
        IconButton(onClick = onRepeatToggle) {
            val (icon, tint) = when (repeatMode) {
                "ONE" -> ImageVector.vectorResource(R.drawable.ic_transport_repeat_one) to WarmWhiteAccent
                "ALL" -> ImageVector.vectorResource(R.drawable.ic_transport_repeat) to WarmWhiteAccent
                else -> ImageVector.vectorResource(R.drawable.ic_transport_repeat) to SoftWhite.copy(alpha = 0.35f)
            }
            Icon(icon, "Repeat", tint = tint, modifier = Modifier.size(voxDims.skipIconSize))
        }
    }
}

// ---- Kept Vow: held-vow glow composable ----

/**
 * Warm-white radial glow halo that appears around the play button while the engine is
 * holding a play vow on behalf of the user (i.e., the play button was pressed during a
 * known-transient USB scan-in-progress gate). Fades in/out with an 800ms ease-in-out
 * tween, mirroring the Steady Flame cog glow visual idiom — same color ([WarmWhiteAccent]),
 * same easing, same alpha target (0.8f). No rotation; pure alpha tween only.
 *
 * Structural independence: does not reuse [TransitionActivityState] (queue-domain enum).
 * Driven directly from [PlaybackViewModel.vowHeld] → [PlaybackEngine.vowHeld] pass-through.
 *
 * The drive input is widened at the
 * [TransportControls] call site to `vowHeld || sessionStarting || seekSettling` —
 * the same glow also reports a session start in flight (tap→sound window,
 * [PlaybackViewModel.isSessionStarting]) and a settling seek on a
 * range-unsupported network stream. One affordance class: "the Engine is working
 * on your intent." The composable itself takes a single Boolean in and draws the glow.
 *
 * Painted BEHIND the Steady Flame canvas and all other play-button layers so it does not
 * occlude the play icon or interfere with click handling.
 *
 * TA1: Renders 0α when [vowHeld] == false; tweens to 0.8α when [vowHeld] == true.
 * TA2: Protects "when engine holds the user's press, play button shows held-vow glow;
 *       when press discharges or vow clears, glow fades within ~800ms."
 */
@Composable
private fun HeldVowGlow(vowHeld: Boolean, modifier: Modifier = Modifier) {
    val glowAlpha by animateFloatAsState(
        targetValue = if (vowHeld) 0.8f else 0f,
        animationSpec = tween(800, easing = androidx.compose.animation.core.EaseInOut),
        label = "vowGlow",
    )
    Canvas(modifier = modifier) {
        if (glowAlpha > 0f) {
            val center = this.center
            val outerRadius = size.minDimension / 2f
            drawCircle(
                brush = Brush.radialGradient(
                    0f to WarmWhiteAccent.copy(alpha = glowAlpha),
                    0.4f to WarmWhiteAccent.copy(alpha = glowAlpha * 0.5f),
                    1f to Color.Transparent,
                    center = center, radius = outerRadius,
                ),
                radius = outerRadius, center = center,
            )
        }
    }
}

// ---- Helpers ----

private fun computeVinylSpinPeriodMs(source: SourceMetadata?): Int {
    if (source == null) return 10_000
    val effectiveRateHz = if (source.codec.startsWith("DSD")) {
        source.sampleRateHz / 64  // DSD bit rate → equiv PCM rate
    } else {
        source.sampleRateHz
    }
    return (10_000 * sqrt(44_100.0 / effectiveRateHz.coerceAtLeast(1)))
        .coerceIn(4_000.0, 10_000.0)
        .toInt()
}

private fun buildFormatKey(
    source: SourceMetadata?,
    render: RenderTruth?,
): String? {
    if (source == null && render == null) return null
    return buildString {
        source?.let { append("${it.codec}:${it.sampleRateHz}:${it.bitDepth}:${it.channelCount}") }
        render?.let { append(":${it.fidelity}") }
        if (render is RenderTruth.DsdRender) append(":${render.transportMode}")
        // A modulated render's wire rate is part of the format identity (the source keys above do not carry it).
        if (render is RenderTruth.ModulatedDsdRender) append(":${render.wire.dsdRateHz}")
    }
}

private fun formatSampleRate(hz: Int): String = when {
    hz % 1000 == 0 -> "${hz / 1000} kHz"
    else -> "${"%.1f".format(hz / 1000.0)} kHz"
}

private fun formatDsdRate(dsdRateHz: Long): String =
    com.voxmachinaaudio.player.audio.dsd.DsdRate.fromBitRateHz(dsdRateHz)?.displayName
        ?: "${dsdRateHz} Hz DSD"

/**
 * Posture-aware heretical badge text for the Now Playing badge.
 *
 * - [HereticalPosture.Resigned] → HERETICAL family: "HERETICAL · NATIVE DSD · <route>" when
 *   [isNativeDsd], "HERETICAL · DECIMATED · <route>" when [isDsdSource] only, or "HERETICAL · <route>"
 *   for PCM.
 * - [HereticalPosture.PenitentGranted] → PENITENT · GRANTED [· modifier].
 * - [HereticalPosture.PenitentNative] → PENITENT · NATIVE [· modifier]; rate-changing transforms
 *   drop "NATIVE" (defensive guard).
 * - [HereticalPosture.PenitentDenied] / [HereticalPosture.Reconnecting] → PENITENT · DENIED.
 * - [HereticalPosture.Selecting] / [HereticalPosture.Closed] → retain-prior; falls back
 *   to the Resigned arm.
 *
 * Parameter note: this function uses [routeSuffix]; the sibling in RenderPipelineCard.kt uses
 * [routeLabel] — the names differ for historical reasons but the logic and output strings are
 * byte-identical across both surfaces (must stay in sync).
 *
 * Must stay in sync with [hereticalBadgeText] in RenderPipelineCard.kt.
 */
private fun hereticalBadgeText(
    posture: HereticalPosture,
    isDsdSource: Boolean,
    routeSuffix: String,
    isNativeDsd: Boolean = false,
): String = when (posture) {
    is HereticalPosture.Resigned -> {
        when {
            isNativeDsd -> "HERETICAL · NATIVE DSD · $routeSuffix"
            isDsdSource -> "HERETICAL · DECIMATED · $routeSuffix"
            else        -> "HERETICAL · $routeSuffix"
        }
    }
    is HereticalPosture.PenitentGranted -> {
        val modifier = when (posture.transformation) {
            is Transformation.DspProcessing          -> "DSP"
            is Transformation.Resample               -> "RESAMPLE"
            is Transformation.Repack.WidenAtDecode   -> "REPACK"
            is Transformation.Repack.NarrowAtSink    -> "REPACK"
            is Transformation.ResampleAndRepack      -> "RESAMPLE"  // RESAMPLE > REPACK by §III.B precedence
            is Transformation.DsdDecimateAndResample -> "RESAMPLE"  // DSD→PCM decimation is rate-change axis
            // A float passthrough is untouched → null.
            null                                     -> null         // passthrough (integer or float)
        }
        if (modifier != null) "PENITENT · GRANTED · $modifier" else "PENITENT · GRANTED"
    }
    is HereticalPosture.PenitentNative -> {
        // SHARED-native tier — NATIVE (no exclusive binding witnessed),
        // same transformation-modifier precedence as GRANTED (the Engine's own work is tier-independent).
        //
        // Defensive guard: mirror RenderPipelineCard.hereticalBadgeText — "NATIVE" only
        // for rate-native transforms. Rate-changing transforms drop "NATIVE". These
        // are structurally unreachable on a native posture, but the guard prevents the lie if
        // the invariant ever breaks.
        when (posture.transformation) {
            is Transformation.DspProcessing          -> "PENITENT · NATIVE · DSP"
            is Transformation.Repack.WidenAtDecode   -> "PENITENT · NATIVE · REPACK"
            // Defensive: rate-changing transforms cannot claim NATIVE.
            is Transformation.Resample               -> "PENITENT · RESAMPLE"
            is Transformation.Repack.NarrowAtSink    -> "PENITENT · REPACK"
            is Transformation.ResampleAndRepack      -> "PENITENT · RESAMPLE"
            is Transformation.DsdDecimateAndResample -> "PENITENT · RESAMPLE"
            null                                     -> "PENITENT · NATIVE"
        }
    }
    is HereticalPosture.PenitentDenied -> "PENITENT · DENIED"
    is HereticalPosture.Reconnecting   -> "PENITENT · DENIED"  // sub-line "reconnecting…" in POSTURE row
    is HereticalPosture.Selecting,
    is HereticalPosture.Closed         -> {
        // Retain-prior. sink.close() emits Closed on
        // every AudioTrack teardown and handlePostureChanged passes it through unfiltered — so
        // Closed DOES reach here at session end. The fallback-HERETICAL label is the correct
        // transient state until the next session installs its posture.
        when {
            isNativeDsd -> "HERETICAL · NATIVE DSD · $routeSuffix"
            isDsdSource -> "HERETICAL · DECIMATED · $routeSuffix"
            else        -> "HERETICAL · $routeSuffix"
        }
    }
}

// Typed-reason network errors are routed through the DismissibleErrorBubble overlay; there is
// no separate error band and no snackbar host for server-departed transients.
//
// The bubble surfaces typed copy unchanged because EngineError.summary is built from
// ProbeFailureReason.userVisibleCopy() at QueueEventBridge.errorBuild sites. Visual
// refusal-vs-failure differentiation is not implemented; a TranscodingRejected
// Allow affordance is doctrinally DEAD — there is no Wide-tier opt-in,
// and transcoded streams are refused
// absolutely. The bubble's tap-to-dismiss is the sole surface for every typed
// reason EXCEPT the MimeUnverifiable case: an error carrying
// DownloadFailureReason.MimeUnverifiable is gated ABOVE the bubble pipeline into the
// canonical MimeUnverifiableDialog (server-side recovery
// copy warrants dialog real estate; refusal-only, single DISMISS). The PVM-side
// engineError StateFlow and serverDepartedEvent SharedFlow remain for future consumers
// (e.g., a future visual-differentiation change) but go unconsumed on this screen.

// ---- Dismissible Error Bubble ----

/**
 * Swipe-to-dismiss + tap × + auto-dismiss after 5s.
 * Fades in on appear, slides out on swipe or timeout.
 */
@Composable
private fun DismissibleErrorBubble(
    error: com.voxmachinaaudio.player.engine.EngineError,
    onDismiss: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    var visible by remember { mutableStateOf(true) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var expanded by remember { mutableStateOf(false) }
    var isOverflowing by remember { mutableStateOf(false) }
    val swipeAlpha = 1f - (offsetX.absoluteValue / 600f).coerceIn(0f, 1f)

    // Dismiss once exit animation finishes
    LaunchedEffect(visible) {
        if (!visible) {
            kotlinx.coroutines.delay(300) // match fadeOut duration
            onDismiss()
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(300)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Geometric Canon II.5: 48dp touch-target floor on the tap-expand surface.
                // The child IconButton currently enforces this via LocalMinimumInteractiveComponentSize,
                // making defaultMinSize a defensive no-op today — but the explicit declaration
                // documents the contract and survives any future IconButton restructure.
                .defaultMinSize(minHeight = 48.dp)
                .offset { IntOffset(offsetX.roundToInt(), 0) }
                .alpha(swipeAlpha)
                .animateContentSize()
                .draggable(
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { delta -> offsetX += delta },
                    onDragStopped = {
                        if (offsetX.absoluteValue > 150f) {
                            visible = false
                        } else {
                            offsetX = 0f
                        }
                    },
                )
                .background(
                    MatteBlack.copy(alpha = 0.92f),
                    RoundedCornerShape(12.dp),
                )
                .border(
                    1.dp, WarmWhiteAccent.copy(alpha = 0.15f),
                    RoundedCornerShape(12.dp),
                )
                .clickable { if (isOverflowing || error.detail != null) expanded = !expanded }
                // registry.S2 canon: horizontal start uses VoxDimensions.horizontalPadding bucket
                // (20/24/28dp C/R/L); top/bottom use spacerXs (6/8/10dp C/R/L). end = 4.dp retained
                // as sub-bucket sentinel — micro-gutter between text Column and close IconButton.
                .padding(
                    start = voxDims.horizontalPadding,
                    end = 4.dp,
                    top = voxDims.spacerXs,
                    bottom = voxDims.spacerXs,
                ),
            verticalAlignment = if (expanded) Alignment.Top else Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = error.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = WarmWhiteAccent,
                        maxLines = if (expanded) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                        onTextLayout = { result -> isOverflowing = result.hasVisualOverflow },
                    )
                    // Fold-with-count marker. Compact ×N
                    // label borrows MarkerPill's visual idiom (small, tinted, terse) as
                    // STYLING ONLY — no MarkerPill invocation (no tally category in the
                    // registry); reuses the bubble's own text color/alpha conventions.
                    if (error.count > 1) {
                        Text(
                            text = "×${error.count}",
                            style = MaterialTheme.typography.labelSmall,
                            color = WarmWhiteAccent.copy(alpha = 0.6f),
                            modifier = Modifier.padding(start = voxDims.spacerXs),
                        )
                    }
                }
                if (expanded && error.detail != null) {
                    Spacer(modifier = Modifier.height(voxDims.spacerXs))
                    Text(
                        text = error.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalTextContrastColors.current.secondary,
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
            // Expand chevron — visible when text overflows or has detail
            if (isOverflowing || error.detail != null || expanded) {
                Text(
                    text = if (expanded) "▲" else "▼",
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalTextContrastColors.current.quaternary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            // No .size(28.dp): it would be
            // below 48dp touch-target floor (geometric.II.5). Material default 48dp
            // target preserved. Inner Icon sized 16.dp as visual sub-bucket sentinel.
            IconButton(
                onClick = { visible = false },
            ) {
                Icon(
                    Icons.Filled.Close, "Dismiss",
                    tint = DimWhite.copy(alpha = 0.6f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}


/**
 * Hosts the NowPlaying overflow menu — Share (first), Sleep Timer + ambient style picker.
 *
 * The Sleep Timer entry is doctrinally separate from ambient selection; the name is
 * retained for blast-radius reasons. The later
 * parameters carry defaults so existing test callsites remain source-compatible.
 *
 * @param sleepTimerState   Current sleep timer state — drives the menu label format.
 *                          Inactive: plain "Sleep Timer". Active: "Sleep Timer · 7:14".
 * @param onSleepTimerClick Called when the Sleep Timer menu entry is tapped.
 * @param onShareClick      Called when the Share entry is tapped.
 * @param shareEnabled      Whether Share is live; false greys it in place (never hidden).
 */
/**
 * The LUMINOUS chrome fade (L2): attached ONLY while [active] (the fade or LUMINOUS is live), so NORMAL, COLLAPSED and
 * the embedded pane carry no extra layer (laws_compendium ui.U2; INV-RT-7). [progress] is read in the layer phase.
 */
private fun Modifier.luminousFadeOut(active: Boolean, progress: () -> Float): Modifier =
    if (active) graphicsLayer { alpha = 1f - progress() } else this

/**
 * The Now Playing collapse chevron — one body for its two homes: the inline header row
 * (`Alignment.CenterStart`, off tablet landscape) and the pager container's top-left corner
 * (`Alignment.TopStart`, on it).
 * 28dp per registry.B2 exception 1 (hero-row affordance); [rotation] is the caller's animated
 * 0→180° collapse turn. Its two homes call `PlaybackViewModel.stepChevron` through [onClick]; they are two of the three
 * NORMAL/COLLAPSED writers (with the inverted entry chevron; Back writes no level).
 * In LUMINOUS the header home is [enabled] = false (inert: the header fades out) and the
 * caller fades it; the tablet-corner home is not composed.
 */
@Composable
private fun CollapseChevron(
    rotation: Float,
    isCollapsed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .size(28.dp)
            .graphicsLayer { rotationZ = rotation },
    ) {
        Icon(
            ImageVector.vectorResource(R.drawable.ic_header_chevron_down),
            contentDescription = if (isCollapsed) "Expand transport controls" else "Collapse transport controls",
            tint = WarmWhiteAccent,
            modifier = Modifier.size(CHEVRON_GLYPH_SIZE),
        )
    }
}

@Composable
internal fun AmbientStyleMenu(
    currentStyle: AmbientStyle,
    onStyleSelected: (AmbientStyle) -> Unit,
    sleepTimerState: SleepTimerState = SleepTimerState.Idle,
    onSleepTimerClick: () -> Unit = {},
    modifier: Modifier = Modifier,
    // In LUMINOUS the picker offers only Share, the sleep timer and the
    // immersion backdrops (the photographs, Chromatic Drift and Bokeh), labelled as the mode's own background. The button itself looks the same in
    // LUMINOUS (parity with the ordinary ambient mode, no disc and no change of tint).
    // Default false renders the ordinary (non-LUMINOUS) menu.
    luminous: Boolean = false,
    // The LUMINOUS stage's renderer and the pick handler: the variant section, shown in LUMINOUS only.
    luminousVariant: LuminousVariant = LuminousVariant.DEFAULT,
    onVariantSelected: (LuminousVariant) -> Unit = {},
    // Reports whether the menu is open, so the summoned controls can be held while it is (L6).
    onOpenChange: (Boolean) -> Unit = {},
    // The Share entry, first in the menu in every state (LUMINOUS included). It is greyed in
    // place, never hidden, while [shareEnabled] is false (a craft is running, or the player's card cannot be shown whole).
    // Defaults keep every existing call site source-compatible.
    onShareClick: () -> Unit = {},
    shareEnabled: Boolean = false,
    // True while a card is being made: the entry carries its state as Sleep Timer does ("Share · crafting"), greyed in place.
    shareCrafting: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    val voxDims = LocalVoxDimensions.current
    val reportOpen by androidx.compose.runtime.rememberUpdatedState(onOpenChange)
    LaunchedEffect(expanded) { reportOpen(expanded) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { reportOpen(false) } }
    Box(modifier = modifier) {
        // registry.B2 narrow exception per registry.H1 hero-framing clause —
        // AmbientStyleMenu has two homes (Lever G): NowPlaying's exception-bound
        // header row off tabletLandscape, and the pager Box's top-end corner on
        // it, where no row exists; .size(28.dp) matches the 28dp CollapseChevron
        // at both. Touch target accepted at 28dp.
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier
                .size(28.dp),
        ) {
            Icon(
                ImageVector.vectorResource(R.drawable.ic_header_menu), if (luminous) "Immersive Background" else "Ambient Style",
                tint = DimWhite.copy(alpha = 0.6f),
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .background(MatteBlack, androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                .auramiteBorderSmall(),
        ) {
            // Share entry, first in the menu, above Sleep Timer. It carries a leading share symbol.
            // Greyed in place at the M3 disabled-content alpha (the archeotech-gated
            // entries' idiom below), because the text and icon carry explicit colours that would otherwise ignore `enabled`.
            val shareAlpha = if (shareEnabled) 1f else 0.38f
            DropdownMenuItem(
                contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
                leadingIcon = {
                    Icon(
                        Icons.Filled.Share,
                        contentDescription = null,
                        tint = DimWhite.copy(alpha = shareAlpha),
                        // 18 dp: a sub-bucket sentinel, the menu's inline-icon size (the header menu glyph is
                        // 18 dp too), not a VoxDimensions token — the menu has no icon-bearing item to take one from.
                        modifier = Modifier.size(18.dp),
                    )
                },
                text = {
                    Text(
                        // Sleep Timer's own suffix idiom: " · " and a lowercase state word, in the item's colour.
                        text = if (shareCrafting) "Share · crafting" else "Share",
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite.copy(alpha = shareAlpha),
                    )
                },
                enabled = shareEnabled,
                onClick = {
                    expanded = false
                    onShareClick()
                },
            )
            // Sleep Timer entry — below Share, above the ambient picker section.
            // Label format: "Sleep Timer" (inactive) or "Sleep Timer · 7:14" (active).
            // Separated from the ambient picker section by a HorizontalDivider.
            DropdownMenuItem(
                contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
                text = {
                    // The countdown helper ticks only while the timer is Active;
                    // dropdown body is otherwise static composition with no incidental ticker.
                    val sleepLabel = when (val s = sleepTimerState) {
                        is SleepTimerState.Idle -> "Sleep Timer"
                        is SleepTimerState.Active -> {
                            val remaining = rememberSleepTimerRemainingMs(s.fireAtEpochMs)
                            "Sleep Timer · ${formatTrackDuration(remaining)}"
                        }
                    }
                    Text(
                        text = sleepLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                    )
                },
                onClick = {
                    expanded = false
                    onSleepTimerClick()
                },
            )
            // Divider — canonical DimWhite.copy(alpha = 0.15f)
            // (precedent: LibraryScreen.kt:1373 in-dropdown-menu context).
            HorizontalDivider(
                color = DimWhite.copy(alpha = 0.15f),
                modifier = Modifier.padding(vertical = 2.dp),
            )

            // LUMINOUS: the mode's own background section replaces the accordion. The five
            // backgrounds come from `LUMINOUS_BACKDROPS` (the three photographs, Chromatic Drift and Bokeh: five).
            if (luminous) {
                DropdownMenuItem(
                    contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
                    text = {
                        Text(
                            text = "Immersive Background",
                            style = MaterialTheme.typography.labelSmall,
                            color = DimWhite,
                        )
                    },
                    onClick = {},
                    enabled = false,
                )
                LUMINOUS_BACKDROPS
                    .forEach { style ->
                        AmbientStyleMenuItem(
                            style, currentStyle, onStyleSelected,
                            textStyle = MaterialTheme.typography.bodySmall,
                            indent = true,
                            unselectedColor = DimWhite,
                            onDismiss = { expanded = false },
                        )
                    }
                // The second section (L11): which renderer the stage draws. It labels what it edits, as the section
                // above does, and writes the mode's own variant slot only (never the ambient style or the photograph).
                HorizontalDivider(
                    color = DimWhite.copy(alpha = 0.15f),
                    modifier = Modifier.padding(vertical = 2.dp),
                )
                DropdownMenuItem(
                    contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
                    text = {
                        Text(
                            text = "Visualizer",
                            style = MaterialTheme.typography.labelSmall,
                            color = DimWhite,
                        )
                    },
                    onClick = {},
                    enabled = false,
                )
                LuminousVariant.entries.forEach { variant ->
                    LuminousVariantMenuItem(variant, luminousVariant, onVariantSelected, onDismiss = { expanded = false })
                }
                return@DropdownMenu
            }
            // Minimal sits top-level for first-class access (the "make ambient be
            // quiet" affordance). Photographic + Procedural are mutually-exclusive
            // accordions (one-open-at-a-time). openCategory's remember(expanded)
            // captures categoryOf(currentStyle) by value at re-key time — do NOT
            // introduce a separate initialCategory let-binding; reordering this
            // declaration would capture a stale value.
            var openCategory by remember(expanded) {
                mutableStateOf(if (expanded) categoryOf(currentStyle) else null)
            }
            AmbientStyleMenuItem(
                AmbientStyle.MINIMAL, currentStyle, onStyleSelected,
                onDismiss = { expanded = false },
            )
            AmbientCategoryRow(
                label = "Photographic",
                isOpen = openCategory == AmbientCategory.PHOTOGRAPHIC,
                isActive = categoryOf(currentStyle) == AmbientCategory.PHOTOGRAPHIC,
                onToggle = {
                    openCategory = if (openCategory == AmbientCategory.PHOTOGRAPHIC) null
                                   else AmbientCategory.PHOTOGRAPHIC
                },
            )
            AnimatedVisibility(
                visible = openCategory == AmbientCategory.PHOTOGRAPHIC,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    AmbientStyleMenuItem(
                        AmbientStyle.BLUR, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.DUAL_PARALLAX, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.PRISMATIC, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                }
            }
            AmbientCategoryRow(
                label = "Procedural",
                isOpen = openCategory == AmbientCategory.PROCEDURAL,
                isActive = categoryOf(currentStyle) == AmbientCategory.PROCEDURAL,
                onToggle = {
                    openCategory = if (openCategory == AmbientCategory.PROCEDURAL) null
                                   else AmbientCategory.PROCEDURAL
                },
            )
            AnimatedVisibility(
                visible = openCategory == AmbientCategory.PROCEDURAL,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    AmbientStyleMenuItem(
                        AmbientStyle.CHROMATIC_DRIFT, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.BOKEH, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.FORGE_HEARTH, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.TOPOGRAPHIC, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.AURORA, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.NOISE_WASH, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                }
            }
            // Material accordion.
            // Houses the five AGSL `RuntimeShader` ambient entries — per-pixel BRDF
            // rendering over normal+roughness+albedo maps. Physical models vary: front-lit
            // BRDF (Auramite Shimmer), transmissive backlight (Lantern Obsidian),
            // stained-glass per-pixel BRDF (Stained Glass), gold-trace anisotropic
            // specular (Etched Cogitator), patinated metal (Tarnished Bronze). Category
            // bound is by wiring (Convention #11: AGSL Paint.shader + nativeCanvas.drawRect,
            // NO graphicsLayer{renderEffect}), not by physical model. The video-hybrid
            // entries (Singularity, Glass Vigil, Vesper Smoke, Noospherica, Aetheric Motes, Lightfall) live under the sibling CINEMATIC
            // accordion below, since their substrate is a pre-rendered video not AGSL.
            AmbientCategoryRow(
                label = "Material",
                isOpen = openCategory == AmbientCategory.MATERIAL,
                isActive = categoryOf(currentStyle) == AmbientCategory.MATERIAL,
                onToggle = {
                    openCategory = if (openCategory == AmbientCategory.MATERIAL) null
                                   else AmbientCategory.MATERIAL
                },
            )
            AnimatedVisibility(
                visible = openCategory == AmbientCategory.MATERIAL,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    AmbientStyleMenuItem(
                        AmbientStyle.AURAMITE_SHIMMER, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.LANTERN_OBSIDIAN, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.STAINED_GLASS, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.ETCHED_COGITATOR, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.TARNISHED_BRONZE, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                }
            }
            // Cinematic accordion.
            // Houses the video-hybrid ambient cohort: pre-rendered HEVC motion clips
            // carried by `MediaPlayer` on `TextureView`, optionally layered beneath
            // per-style overlays (Glass Vigil's top-crush graduated vignette, Vesper Smoke's,
            // Noospherica's, Aetheric Motes' and Lightfall's palette tint). The
            // 3D-looking quality is baked into the source clip, not synthesised at
            // runtime via AGSL — so the Sealed Archeotech sub-doctrine (no animated
            // fallback / minSdk=33 / archeotech-grey) does NOT bind these entries.
            AmbientCategoryRow(
                label = "Cinematic",
                isOpen = openCategory == AmbientCategory.CINEMATIC,
                isActive = categoryOf(currentStyle) == AmbientCategory.CINEMATIC,
                onToggle = {
                    openCategory = if (openCategory == AmbientCategory.CINEMATIC) null
                                   else AmbientCategory.CINEMATIC
                },
            )
            AnimatedVisibility(
                visible = openCategory == AmbientCategory.CINEMATIC,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    AmbientStyleMenuItem(
                        AmbientStyle.SINGULARITY, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.GLASS_VIGIL, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.VESPER_SMOKE, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.NOOSPHERICA, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.AETHERIC_MOTES, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                    AmbientStyleMenuItem(
                        AmbientStyle.LIGHTFALL, currentStyle, onStyleSelected,
                        textStyle = MaterialTheme.typography.bodySmall,
                        indent = true,
                        unselectedColor = DimWhite,
                        onDismiss = { expanded = false },
                    )
                }
            }
        }
    }
}

@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal enum class AmbientCategory { PHOTOGRAPHIC, PROCEDURAL, MATERIAL, CINEMATIC }

/**
 * The LUMINOUS (immersive) background admission set, in picker order: the photographic three, then Chromatic Drift
 * and Bokeh Orbs. The one source for the picker, the seed/restore and the pick guard.
 */
internal val LUMINOUS_BACKDROPS: List<AmbientStyle> = listOf(
    AmbientStyle.BLUR, AmbientStyle.DUAL_PARALLAX, AmbientStyle.PRISMATIC,
    AmbientStyle.CHROMATIC_DRIFT, AmbientStyle.BOKEH,
)

/** Whether [style] may be the LUMINOUS background. Singularity and every other style stay out. */
internal fun isLuminousBackdrop(style: AmbientStyle): Boolean = style in LUMINOUS_BACKDROPS

@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal fun categoryOf(style: AmbientStyle): AmbientCategory? = when (style) {
    AmbientStyle.MINIMAL -> null
    AmbientStyle.BLUR, AmbientStyle.DUAL_PARALLAX, AmbientStyle.PRISMATIC ->
        AmbientCategory.PHOTOGRAPHIC
    // MATERIAL — ambients using AGSL `RuntimeShader` for per-pixel BRDF GPU rendering
    // over normal+roughness+albedo maps. Physical models vary: front-lit BRDF
    // (Auramite Shimmer — Lambertian-power approximation against Sobel-derived
    // normals + inverse-luminance roughness); transmissive backlight (Lantern
    // Obsidian — substrate as opacity mask + 4-light Gaussian pixel-space falloff
    // in golden tint); stained-glass per-pixel BRDF on cells + Phong on lead
    // (Beheld Chapel); gold-trace chroma+luma gated emission + horizontal-grain
    // anisotropic specular (Etched Cogitator — hybrid surface register, two
    // additive layers with substrate-wide constant grain tangent T=(1,0) and
    // local two-axis chroma+luma mask); patinated metal (Tarnished Bronze).
    // Category bound is by wiring (Convention #11: Paint.shader + nativeCanvas.drawRect,
    // NO graphicsLayer{renderEffect}), not by physical model.
    // The AGSL material register is distinct from the CINEMATIC video-baked register
    // (both register 3D-looking output, but via different mechanisms).
    // All five MATERIAL entries are sealed under Sealed Archeotech doctrine:
    // no animated fallback register; sub-Tiramisu picker entry is
    // archeotech-greyed. AGSL-only; minSdk=33 for all five. Sub-Tiramisu devices see
    // the archeotech-greyed picker entry, the defensive BlurAmbient dispatch in
    // AmbientBackground.kt, and the LaunchedEffect write-through in NowPlayingScreen
    // that reconciles persisted state.
    AmbientStyle.AURAMITE_SHIMMER -> AmbientCategory.MATERIAL
    AmbientStyle.LANTERN_OBSIDIAN -> AmbientCategory.MATERIAL
    AmbientStyle.STAINED_GLASS -> AmbientCategory.MATERIAL
    AmbientStyle.ETCHED_COGITATOR -> AmbientCategory.MATERIAL
    AmbientStyle.TARNISHED_BRONZE -> AmbientCategory.MATERIAL
    // CINEMATIC — video-baked motion ambients. MediaPlayer + TextureView carry a
    // pre-rendered H.264/HEVC loop; the "3D" or "photographic" quality is baked
    // into the source clip rather than synthesised at runtime. NO AGSL render path
    // means the Sealed Archeotech sub-doctrine (no animated fallback / minSdk=33 /
    // archeotech-grey) does NOT bind these entries — all keep `minSdk = 29` and
    // none is grey-out on any device.
    //
    // Singularity: Kerr black-hole cosmos loop.
    // Glass Vigil: rainy-window cityscape loop.
    // Vesper Smoke: smoke loop tinted by the album palette.
    // Noospherica: lines-and-nodes loop tinted by the album palette.
    // Aetheric Motes: drifting-dust loop tinted by the album palette.
    // Lightfall: light-streak loop tinted by the album palette.
    AmbientStyle.SINGULARITY -> AmbientCategory.CINEMATIC
    AmbientStyle.GLASS_VIGIL -> AmbientCategory.CINEMATIC
    AmbientStyle.VESPER_SMOKE -> AmbientCategory.CINEMATIC
    AmbientStyle.NOOSPHERICA -> AmbientCategory.CINEMATIC
    AmbientStyle.AETHERIC_MOTES -> AmbientCategory.CINEMATIC
    AmbientStyle.LIGHTFALL -> AmbientCategory.CINEMATIC
    // All remaining procedurals (Chromatic Drift, Bokeh Orbs, Forge Hearth,
    // Topographic, Aurora, Noise Wash) → PROCEDURAL.
    //
    // IMPORTANT — future AmbientStyle additions: the Reactive Ambient Family
    // (Quasar, Pillars, Anima Mechanica per MEMORY.md Visions) and any subsequent
    // entries will silently route to PROCEDURAL via this `else` arm. If those
    // rites intend a different category placement (Photographic, MATERIAL,
    // CINEMATIC, or a new category like Reactive), each MUST add an explicit
    // branch above this `else` as part of its own scope. Do not extend silently.
    else -> AmbientCategory.PROCEDURAL
}

/**
 * Parent row for the accordion picker. Inherits labelLarge
 * SemiBold from DropdownMenuItem default; active/inactive signaled by COLOR
 * ALONE (WarmWhiteAccent when its category hosts currentStyle, else DimWhite).
 * No fontWeight override.
 */
@Composable
private fun AmbientCategoryRow(
    label: String,
    isOpen: Boolean,
    isActive: Boolean,
    onToggle: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    DropdownMenuItem(
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // No fontWeight override — inherit labelLarge SemiBold from DropdownMenuItem
                // text-slot LocalTextStyle. Active/inactive signaled by color alone, matching
                // EqDialogs:175 precedent. maxLines=1 + Ellipsis prevents soft-wrap mismatch
                // between "Photographic" (12 chars) and "Procedural" (10 chars) at fontScale 2.0
                // when the M3 DropdownMenu is anchor-edge constrained.
                Text(
                    label,
                    color = if (isActive) WarmWhiteAccent else DimWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (isOpen) "▲" else "▼",
                    color = DimWhite,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        },
        onClick = onToggle,
        contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
    )
}

/** One entry of the LUMINOUS picker's variant section: the same row as a photograph's, selected in the accent. */
@Composable
private fun LuminousVariantMenuItem(
    variant: LuminousVariant,
    current: LuminousVariant,
    onSelected: (LuminousVariant) -> Unit,
    onDismiss: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val isSelected = variant == current
    DropdownMenuItem(
        text = {
            Text(
                text = "$MENU_INDENT${variant.label}",
                color = if (isSelected) WarmWhiteAccent else DimWhite,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                style = MaterialTheme.typography.bodySmall,
            )
        },
        onClick = {
            onSelected(variant)
            onDismiss()
        },
        contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
    )
}

/**
 * Leaf row in the Folded Stable accordion picker. Used for both the Minimal
 * top-level leaf AND for accordion children (Photographic / Procedural /
 * Material / Cinematic).
 *
 * Defaults preserve the plain rendering for the Minimal
 * leaf — `textStyle = null` falls through to `LocalTextStyle.current` (M3
 * DropdownMenuItem's labelLarge), `indent = false` emits the bare label,
 * `unselectedColor = SoftWhite` matches the original color at
 * the original call site. Accordion-child call sites override: `textStyle = bodySmall`,
 * `indent = true`, `unselectedColor = DimWhite` per :6917-6990.
 *
 * **Convention #12 — archeotech grey-out path:**
 * If `style.minSdk > Build.VERSION.SDK_INT`, the entry is rendered with disabled-content
 * alpha (M3 0.38f) and its `onClick` displays an inline archeotech message (the
 * `archeotechHint` text) instead of selecting the style. The entry remains tap-detectable
 * (≥48dp DropdownMenuItem floor → Canon II.5 satisfied) so the user can discover why
 * the entry is gated. All existing AmbientStyle entries default to `minSdk = 29` so
 * this path is inert for them; any style with `minSdk > 31` (all five MATERIAL entries:
 * `AURAMITE_SHIMMER`, `LANTERN_OBSIDIAN`, `ETCHED_COGITATOR`, `STAINED_GLASS`,
 * `TARNISHED_BRONZE`, all `minSdk=33`) enters the disabled branch on API 31-32 devices.
 *
 * **Sealed Archeotech doctrine:** API-gated AGSL ambient entries are
 * visible-but-disabled on sub-Tiramisu devices. **No animated fallback render path is
 * permitted in the AGSL-rendered MATERIAL sub-class** — sub-Tiramisu devices see the
 * archeotech-greyed picker entry and a static dim-color empty-state if dispatch is
 * ever reached (SG-1 / SG-3 runtime failure on API 33+). This binds the five AGSL
 * MATERIAL entries (AURAMITE_SHIMMER, LANTERN_OBSIDIAN, STAINED_GLASS, ETCHED_COGITATOR,
 * TARNISHED_BRONZE — all `minSdk=33`).
 *
 * **Doctrinal scope clarification:**
 * the no-animated-fallback / minSdk=33 /
 * archeotech-grey rules apply to *AGSL-rendered* MATERIAL entries specifically. The
 * CINEMATIC entries (SINGULARITY, GLASS_VIGIL, VESPER_SMOKE, NOOSPHERICA, AETHERIC_MOTES, LIGHTFALL — pre-rendered HEVC source decoded
 * via MediaPlayer + TextureView) do not synthesise 3D at runtime, have no AGSL
 * render path to fall back from, and run on the project's `minSdk = 29`. They appear
 * under the Cinematic accordion (sibling to Material) without archeotech-grey.
 * Future CINEMATIC entries follow the same pattern; future AGSL-rendered MATERIAL
 * entries inherit the Sealed Archeotech sub-doctrine in full.
 *
 * RTL note: `indent = true` prepends [MENU_INDENT], two Unicode spaces (U+0020). On LTR
 * locales this reads as a left-edge indent; on RTL the spaces would land
 * at the visual leading edge, same as the EqDialogs Import-submenu precedent.
 * If/when Vox introduces RTL support, both this composable and the EqDialogs
 * accordion will need start-padding via `Modifier`, not string spaces.
 */
@Composable
private fun AmbientStyleMenuItem(
    style: AmbientStyle,
    currentStyle: AmbientStyle,
    onSelected: (AmbientStyle) -> Unit,
    textStyle: TextStyle? = null,
    indent: Boolean = false,
    unselectedColor: Color = SoftWhite,
    onDismiss: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val isArcheotechGated = style.minSdk > android.os.Build.VERSION.SDK_INT
    val labelText = if (indent) "$MENU_INDENT${style.label}" else style.label
    val hintText = if (indent) "$MENU_INDENT$ARCHEOTECH_HINT" else ARCHEOTECH_HINT
    // Convention #12: a tap on an archeotech-gated entry surfaces the hint in-line and
    // does NOT dismiss the picker (user may still browse other entries); GatedMenuItem
    // holds that behaviour.
    GatedMenuItem(
        label = labelText,
        gatedReason = if (isArcheotechGated) hintText else null,
        selected = style == currentStyle,
        onSelect = {
            onSelected(style)
            onDismiss()
        },
        textStyle = textStyle,
        unselectedColor = unselectedColor,
        contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = MENU_ITEM_VERTICAL_PADDING),
    )
}

/** The picker's one indent for a child row: [AmbientStyleMenuItem]'s `indent` and the visualizer rows share it, never a literal of their own. */
private const val MENU_INDENT = "  "

/** Log tag for the screen's pager machinery (the settle effect's `Recenter` re-assertion line). */
private const val NOW_PLAYING_TAG = "NowPlayingScreen"

/** The picker's row padding above and below, one figure for every row of the menu (ambient styles, variants, section labels). */
private val MENU_ITEM_VERTICAL_PADDING = 4.dp

// Convention #12 archeotech hint text, shown in-line at archeotech-gated picker entries on tap.
private const val ARCHEOTECH_HINT = "Requires Android 13+"
