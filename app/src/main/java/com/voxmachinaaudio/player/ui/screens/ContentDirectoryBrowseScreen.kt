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

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.albumCollator
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.voxmachinaaudio.player.ui.components.CogitatingSigil
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import com.voxmachinaaudio.player.ui.components.FolderBreadcrumb
import com.voxmachinaaudio.player.ui.components.LazyVerticalScrollbarOverlay
import com.voxmachinaaudio.player.ui.components.SearchBar
import com.voxmachinaaudio.player.ui.components.searchPlaceholderFor
import com.voxmachinaaudio.player.ui.components.TrackRow
import com.voxmachinaaudio.player.ui.components.ViewModeSelector
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.components.buildLetterIndexMap
import com.voxmachinaaudio.player.ui.components.lazyVerticalScrollbar
import com.voxmachinaaudio.player.ui.components.toTrackRowModel
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.voxmachinaaudio.player.ui.viewmodel.BrowseState
import com.voxmachinaaudio.player.ui.viewmodel.ContentDirectoryBrowseViewModel
import com.voxmachinaaudio.player.ui.viewmodel.GatheredOrdering
import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb

/**
 * UPnP ContentDirectory browse screen.
 *
 * Renders containers and tracks from a [LibrarySource], starting at the root of the
 * lane's resolved view when the lane offers views, else at [rootContainerId]. Internal container navigation maintains a stack so the user
 * can drill down (container → children) and back-navigate via [BackHandler] or
 * the on-screen back button.
 *
 * **BrowsePageResult handling:**
 * - [BrowsePageResult.Page] — accumulate tracks/containers, update UI progressively.
 * - [BrowsePageResult.Completed] — stop loading indicator.
 * - [BrowsePageResult.PartialWithError] — show accumulated results + warning banner.
 * - [BrowsePageResult.Error(isAuthRequired=true)] — show auth-required message.
 * - [BrowsePageResult.Error(isAuthRequired=false)] — show error state.
 *
 * All five variants are handled exhaustively (charter.§I.1).
 *
 * Empty state is explicit when [BrowsePageResult.Completed] with 0 items (charter.§I.1).
 *
 * @param source [LibrarySource] for the target server.
 * @param rootContainerId The initial ContentDirectory container ID to browse. Used only when
 *   the lane offers no views; otherwise the root comes from the lane's resolved view.
 * @param onBack Called when the user navigates back past the root container.
 * @param onNetworkTrackTap Called when the user taps a track row. Receives the tapped
 *   [NetworkTrack], the full list of tracks in the current container, the tapped row's
 *   position in that list, so that the ViewModel can enqueue the entire container with the
 *   tapped row as start position (a list can hold the same track twice), and the Now Playing
 *   scope label for the queue (see [onPlayTracks]).
 * @param initialContainerStack The container breadcrumb stack to restore on entry.
 *   Pass [emptyList] for a fresh navigation session; pass the ViewModel's persisted stack
 *   to restore after a tab switch. Each entry is a [NetworkContainerCrumb].
 * @param onPushContainer Called when the user drills into a container. Receives the
 *   containerId and displayName so the ViewModel can persist the breadcrumb.
 * @param onPopContainer Called when the user presses back within the container stack.
 * @param onClearNavigation Called when the user back-navigates past the root container
 *   (triggering the [onBack] exit path).
 * @param currentPlayingUri The live now-playing URI
 *   — threaded from the shared `playbackVm.currentPlayingUri` at the route wrapper, the
 *   SAME live value [com.voxmachinaaudio.player.ui.screens.LibraryScreen] compares
 *   `song.uri` against for the local now-playing indicator. A track row's playing state
 *   is `track.uri == currentPlayingUri`, mirroring the local canon's `song.uri ==
 *   currentPlayingUri`. `null` (the default) renders no row as playing — used by
 *   previews and any caller that hasn't wired live playback state.
 * @param initialSortMode The user's standing network-browse sort preference.
 *   VM-hoisted the same way
 *   [initialContainerStack] is, so it survives this composable's disposal on a track
 *   tap (`onNetworkTrackTap` -> `onShowNowPlaying`). Sourced from
 *   `playbackVm.currentNetworkBrowseSortMode` at the route wrapper.
 * @param onSortModeChange Called when the user picks a sort option from the dropdown,
 *   so the ViewModel can persist the standing preference — mirrors [onPushContainer]'s
 *   VM-persistence idiom.
 * @param initialFolderSortMode The standing sort for folder listings, held apart from
 *   [initialSortMode] as local's folder sort is held apart from its library sort; title until
 *   chosen. VM-hoisted like [initialSortMode], from `playbackVm.currentNetworkFolderSortMode`.
 * @param onFolderSortModeChange Called when the user picks a sort option in a folder listing,
 *   so the ViewModel can persist the folder sort; the views' sort is never written by it.
 * @param initialViewMode The standing network-browse view the user last chose.
 * @param heldViewMode The view the ViewModel holds for this browse, or `null` on a fresh
 *   entry. Takes precedence over [initialViewMode] so a restore rebuilds under the root it
 *   left.
 * @param onViewHeld Called once on entry with the view this visit opened under.
 * @param onViewChosen Called when the user picks a live view in the selector, so the
 *   ViewModel can persist it, hold it, and drop the held children.
 * @param onPlayTracks Called by the Play All and Shuffle All of a Tracks view, an album page and an
 *   artist page, and by Play folder and Shuffle folder, with the first track, the list to queue, and the
 *   Now Playing scope label for the queue. The label is the name of the container the queue starts from,
 *   as the local library names it: an album, an artist, a folder below the root or a playlist; null (no
 *   label) on a Tracks view, a view root or a search. Unlike [onNetworkTrackTap] it is expected to leave
 *   the screen where it is.
 */
@Composable
fun ContentDirectoryBrowseScreen(
    source: LibrarySource,
    rootContainerId: String,
    onBack: () -> Unit,
    onNetworkTrackTap: (NetworkTrack, List<NetworkTrack>, Int, String?) -> Unit,
    initialContainerStack: List<NetworkContainerCrumb> = emptyList(),
    onPushContainer: (containerId: String, displayName: String) -> Unit = { _, _ -> },
    onPopContainer: () -> Unit = {},
    onClearNavigation: () -> Unit = {},
    currentPlayingUri: String? = null,
    initialSortMode: BrowseSort = BrowseSort.ServerDefault,
    onSortModeChange: (BrowseSort) -> Unit = {},
    initialFolderSortMode: BrowseSort = BrowseSort.TITLE,
    onFolderSortModeChange: (BrowseSort) -> Unit = {},
    initialViewMode: LibraryViewMode = LibraryViewMode.ALBUMS,
    heldViewMode: LibraryViewMode? = null,
    onViewHeld: (LibraryViewMode) -> Unit = {},
    onViewChosen: (LibraryViewMode) -> Unit = {},
    onPlayTracks: (NetworkTrack, List<NetworkTrack>, String?) -> Unit = { first, queue, label -> onNetworkTrackTap(first, queue, 0, label) },
) {
    val voxDims = LocalVoxDimensions.current
    // The views this lane offers (empty for a lane with no view selector). Collected live
    // for the selector's gated states; the entry view below is resolved once from the
    // offers as they stand on entry, so a later offer change never moves the user.
    val viewOffersFlow = remember(source) { source.browseViews() }
    val viewOffers by viewOffersFlow.collectAsStateWithLifecycle()
    // The lane's answer revision: it changes once a lane's answers for a container change after the
    // browse began (see [LibrarySource.answersRevision]); the remembered lane reads below are keyed on it.
    val answersRevisionFlow = remember(source) { source.answersRevision() }
    val answersRevision by answersRevisionFlow.collectAsStateWithLifecycle()
    val entryView = remember {
        resolveNetworkEntryView(heldViewMode ?: initialViewMode, viewOffersFlow.value)
    }
    var currentView by remember { mutableStateOf(entryView?.view) }
    LaunchedEffect(Unit) { entryView?.let { onViewHeld(it.view) } }
    val gatedReasons = viewOffers.mapNotNull { (mode, offer) ->
        when (offer) {
            is ViewOffer.Live -> null
            ViewOffer.Checking -> mode to stringResource(R.string.network_browse_view_checking)
            is ViewOffer.Greyed -> mode to stringResource(
                when (offer.reason) {
                    GreyedReason.NO_PERFORMER_ROLES -> R.string.network_browse_view_no_performer_roles
                    GreyedReason.UNANSWERED -> R.string.network_browse_view_unanswered
                    GreyedReason.NO_ARTISTS_LISTED -> R.string.network_browse_view_no_artists_listed
                    GreyedReason.FOLDERS_REPEAT_ARTISTS -> R.string.network_browse_view_folders_repeat_artists
                    GreyedReason.NO_FOLDERS_LISTED -> R.string.network_browse_view_no_folders_listed
                },
            )
        }
    }.toMap()
    // Container navigation stack: list of (containerId, containerTitle) pairs.
    // Index 0 = root. Current container = last entry.
    //
    // Invariant: containerStack == [root] + persistedChildren, ALWAYS — the root
    // is a local-only synthetic entry (the resolved view's root when the lane offers
    // views, else rootContainerId; paired with rootLabel) that is never
    // itself pushed to the VM's currentNetworkContainerStack (see
    // PlaybackViewModel.pushNetworkContainer, only ever called on drill-into-child
    // at this screen's ContainerRow onClick, never at the root). [buildBreadcrumbSeed]
    // below prepends the root uniformly on BOTH the fresh-entry path (empty
    // initialContainerStack) and the tab-switch-restore path (VM-hoisted children),
    // so a tab-switch-restore never renders the first drilled child AS the
    // root, which would make the true root unreachable.
    val rootLabel = stringResource(R.string.network_browse_root_label)
    val containerStack = remember {
        mutableStateListOf(
            *buildBreadcrumbSeed(
                restoredChildren(heldViewMode, entryView, initialContainerStack),
                entryView?.rootContainerId ?: rootContainerId,
                rootLabel,
            ).toTypedArray(),
        )
    }
    val currentContainerId = containerStack.last().first
    val currentTitle = containerStack.last().second

    // Two retained sort choices PERSIST across container navigation (no
    // `currentContainerId` remember key): [viewSortMode], for the views and everything under
    // them, and [folderSortMode], for folder listings, held apart as local holds its
    // `folderSortMode` apart from its library sort (MainActivity.kt). [sortMode] below is the
    // one this container reads. Network capabilities differ per container, though, so the
    // retained CHOICE and the value actually SENT to the wire are deliberately two different
    // reads — see [effectiveSort] below. The dropdown shows and selects [sortMode]; the chip's
    // own label shows that order only where the container applies it, and Default otherwise
    // (see [shownSortMode]).
    //
    // [sortMode] feeds
    // a SECOND, independent read: [effectiveClientSort] below, the
    // in-memory CLIENT tier. [effectiveSort]/[sortCapabilities] (the WIRE
    // read, re-queries the server on change) and
    // [effectiveClientSort]/[clientSortKeys] (the IN-MEMORY read, reorders
    // the already-accumulated [browseState] with no re-query) are two
    // DIFFERENT projections of the same retained choice, gated by two
    // DIFFERENT capability sets that a container never satisfies both of
    // at once (see [LibrarySource.clientSortCapabilities]'s own KDoc on the
    // never-both partition). A container that satisfies NEITHER (e.g. an
    // album-track listing) shows no sort control at all, and
    // the retained choice is kept for a container that can honor it.
    //
    // [viewSortMode] is sourced from [initialSortMode] and [folderSortMode] from
    // [initialFolderSortMode] — the VM-hoisted standing preferences
    // (`playbackVm.currentNetworkBrowseSortMode` and `currentNetworkFolderSortMode`, mirroring
    // [initialContainerStack]'s own VM-hoist) — rather than keyless composition
    // `remember`s, so the choices survive this composable's disposal on a track
    // tap (`onNetworkTrackTap` -> `onShowNowPlaying`). Every set routes
    // through [onSortModeChange] or [onFolderSortModeChange] so the VM stays the source of
    // truth; each local var tracks its choice for the same-composition-instance responsiveness
    // the dropdown needs (no flow round-trip on every tap).
    var viewSortMode by remember { mutableStateOf(initialSortMode) }
    // A folder listing has its own sort, separate from the views' (as local's folder sort is held
    // apart from its library sort): held by the ViewModel through [initialFolderSortMode], title
    // by default, and never written to or read from [viewSortMode].
    var folderSortMode by remember { mutableStateOf(initialFolderSortMode) }
    var showSortDropdown by remember { mutableStateOf(false) }

    // The half-typed query is
    // transient composition-local state, deliberately NOT VM-hoisted: unlike
    // [sortMode]/[containerStack], the SUBMITTED search lives durably as the
    // `"search:"`-shaped crumb pushed onto the VM-hoisted container stack
    // itself (see the search-submit handler below) — a half-typed, un-submitted
    // query has no durable meaning and is honestly discarded whenever
    // [currentContainerId] changes for ANY reason (the reset LaunchedEffect
    // below keys on `currentContainerId`, not on "track tap" or "tab switch"
    // specifically — ordinary folder drill-down/back-navigation resets it
    // too).
    //
    // Note: a
    // SUBMITTED search's field-text echo is ALSO not restored on a
    // tab-switch-restore that lands back on a search container — the
    // container + results restore via [buildBreadcrumbSeed] (the crumb and
    // the VM-hoisted browse state survive), but this transient `searchQuery`
    // starts back at `""`, so the field itself renders empty even though the
    // breadcrumb and results still show the search. This is an intentional
    // consequence of keeping the field transient.
    var searchQuery by remember { mutableStateOf("") }

    // The tab of an artist's page; Albums first, as the local artist page.
    var artistTab by rememberSaveable(currentContainerId) { mutableStateOf(ArtistPageTab.ALBUMS) }

    // Computed once per
    // (source, containerId) recomposition key rather than on every
    // recomposition; [effectiveSort] below reads this remembered value.
    val sortCapabilities = remember(source, currentContainerId, answersRevision) { source.sortCapabilities(currentContainerId) }

    // The order this container is shown in once it has been gathered whole, or null when its
    // rows show as they arrive (see [LibrarySource.gatheredSort]).
    val gatheredSort = remember(source, currentContainerId, answersRevision) { source.gatheredSort(currentContainerId) }

    // An artist's page (Albums and Tracks tabs: its albums show as they arrive, only its tracks are
    // gathered), and an Artists root (container rows under the ARTISTS header, no tracks of its
    // own, whose container rows are gathered).
    val isArtistPage = remember(source, currentContainerId) { source.isArtistPage(currentContainerId) }
    val artistsRoot = remember(source, currentContainerId, gatheredSort, answersRevision) {
        gatheredSort != null && source.containersHeader(currentContainerId) == ContainersHeader.ARTISTS
    }
    val gathersContainers = artistsRoot
    // Which Play All row, if any, this container carries (see [playRowKind]).
    val rowKind = remember(source, currentContainerId, answersRevision) { playRowKind(source, currentContainerId) }
    // The Now Playing scope label every queue start here sets (see [networkQueueLabel]).
    val queueLabel: String? = networkQueueLabel(source, containerStack, rowKind)

    // The CLIENT tier's own structural
    // candidate set, mirroring [sortCapabilities]'s own (source,
    // currentContainerId)-keyed remember above (this is the SAME
    // synchronous-pure, per-lane answer, just the OTHER of the two
    // mutually-exclusive tiers — see [LibrarySource.clientSortCapabilities]'s
    // own KDoc). Pruned against the ACTUAL loaded [browseState] below via
    // [clientSortKeys] — this remembered value is only the STRUCTURAL
    // candidate, not yet gated on completeness or real data presence.
    val clientSortCandidates = remember(source, currentContainerId, answersRevision) { source.clientSortCapabilities(currentContainerId) }

    // The sort this container reads: the folder sort in a folder listing, else the views' sort.
    val isFolderView = remember(source, currentContainerId) { source.isFolderListing(currentContainerId) }
    val sortMode = if (isFolderView) folderSortMode else viewSortMode

    // The value actually
    // sent to the wire. If the retained [sortMode] is NOT in this container's
    // own [sortCapabilities], the container cannot honor it (e.g. the user
    // sorted a Subsonic root album sweep, then drilled into a container with
    // no sort vocabulary at all) — [effectiveSort] falls back to
    // [BrowseSort.ServerDefault] for THAT container only, preserving the
    // dormancy contract (album-track containers still get ServerDefault)
    // without discarding the user's retained choice for when they return to
    // a container that CAN honor it.
    val effectiveSort = if (sortMode in sortCapabilities) sortMode else BrowseSort.ServerDefault

    // ViewModel owned by this destination's back-stack entry: it outlives this composable
    // (a track tap, a tab switch) and ends when the entry is popped.
    val browseViewModel: ContentDirectoryBrowseViewModel = viewModel()
    // Restart browse collection whenever the source, container, or effective
    // sort changes: a sort change RE-QUERIES the
    // server (this is the entire re-query mechanism for the SERVER tier;
    // this ViewModel itself performs no client-side sort anywhere — see
    // [ContentDirectoryBrowseViewModel.startBrowse]'s own KDoc). Keyed on
    // [effectiveSort], NOT the raw retained [sortMode], so a container
    // change that does not alter the wire-bound value (the choice is honored
    // identically, or is dormant-ServerDefault both before and after) does
    // not trigger a redundant re-query.
    //
    // A SECOND tier sits alongside
    // this one — the CLIENT tier, [clientSortKeys]/[effectiveClientSort]
    // below — which reorders the already-accumulated [browseState] IN
    // MEMORY and never touches this LaunchedEffect or its re-query. The two
    // tiers are independent: this effect's key list does not
    // include the client tier's keys.
    LaunchedEffect(source, currentContainerId, effectiveSort) {
        browseViewModel.startBrowse(source, currentContainerId, effectiveSort)
    }
    // The ONLY browse collection is the one
    // startBrowse() runs above — this screen does not collect source.browseTracks
    // itself. browseState is a pure render of the ViewModel-owned accumulation,
    // and its error/isAuthError/authRealm/hasPartialResults/partialError fields are
    // the single surface for both total- and partial-failure rendering below.
    val browseState by browseViewModel.browseState.collectAsStateWithLifecycle()

    // The CLIENT tier's own honesty gate.
    // Fidelity-truth floor: a client re-sort NEVER runs over
    // a partial accumulation — `isComplete && !hasPartialResults` is the
    // SAME completeness predicate the rest of this screen already treats as
    // "the accumulation is done" (see the partial-results warning banner
    // below), asked here BEFORE [clientSortCandidates] is pruned against
    // the loaded [browseState.tracks]/[browseState.containers] via
    // [availableClientSortKeys]. An incomplete container always yields
    // [emptySet] here — no client sort control renders, and
    // [effectiveClientSort] falls through to `null` (as-loaded order) below.
    //
    // The gate itself lives in [gatedClientSortKeys] (`NetworkBrowseSort.kt`,
    // pure and JVM-tested), not this inline expression; this `remember`
    // block only wraps that call so it recomputes solely when one of its own
    // keys actually changes, not on every unrelated recomposition.
    //
    // A gathered container that gathered no rows (a server whose tracks root lists only the
    // playlists folder, or an Artists root with no artists) has nothing to order, so it offers no
    // client sort either.
    val loadedTracks = browseState.tracks
    val loadedContainers = browseState.containers
    val isPinnedRow = { container: NetworkContainer -> source.supportsPlaylists() && source.isPlaylistsContainer(container.id) }
    // The rows a gathered container gathers: its container rows other than the pinned playlists row
    // on an Artists root, else its tracks.
    val gatheredRows = remember(loadedTracks, loadedContainers, artistsRoot) {
        if (artistsRoot) loadedContainers.count { !isPinnedRow(it) } else loadedTracks.size
    }
    val clientSortKeys = remember(clientSortCandidates, gatheredSort, gatheredRows, browseState.isComplete, browseState.hasPartialResults, browseState.tracks, browseState.containers) {
        if (gatheredSort != null && gatheredRows == 0) {
            emptySet()
        } else {
            gatedClientSortKeys(browseState.isComplete, browseState.hasPartialResults, clientSortCandidates, browseState.tracks, browseState.containers)
        }
    }

    // The value actually APPLIED
    // in-memory, mirroring [effectiveSort]'s own capability-gate shape for
    // the client tier: `null` means "no client key currently applies" (the
    // as-loaded/server order renders unchanged).
    // A folder listing whose stored sort its songs cannot honor orders by Title, the folder default.
    // A container that declares a default client sort opens in it once that sort can be applied.
    val declaredDefaultSort = remember(source, currentContainerId, answersRevision) { source.defaultClientSort(currentContainerId) }
    val heldDefaultSort = declaredDefaultSort?.takeIf { it in clientSortKeys }
    val effectiveClientSort = sortMode.takeIf { it in clientSortKeys }
        ?: BrowseSort.TITLE.takeIf { isFolderView && it in clientSortKeys }
        ?: heldDefaultSort

    // The DISPLAYED container/track
    // lists every render site below reads, instead of `browseState.containers`/
    // `browseState.tracks` directly. A `null` [effectiveClientSort] is the
    // identity path (no reorder); a non-null one reorders the accumulated
    // set via [sortNetworkContainers]/[sortNetworkTracks] (pure, JVM-tested
    // — [NetworkBrowseSortTest]). Remembered on the source list + the
    // applied key so a reorder only recomputes when either actually
    // changes, not on every unrelated recomposition.
    //
    // Containers route through
    // [pinFirst] rather than calling [sortNetworkContainers] directly: the
    // synthetic `"Server Playlists"` folder ([LibrarySource.isPlaylistsContainer],
    // gated on [LibrarySource.supportsPlaylists] so a lane that never emits
    // the folder never pins anything) must stay FIRST on every sort key
    //, even for a lane like Plex whose root `clientSortCapabilities`
    // is the full set and would otherwise reorder the folder in among
    // ordinary rows. `effectiveClientSort ?: BrowseSort.ServerDefault` feeds
    // [pinFirst] the same identity-mode no-op [sortNetworkContainers] already
    // honors.
    // An artist's albums show as they arrive, in title order unless the user chose another.
    // A folder listing's subfolders are always in name order, as local's folder tree; the folder
    // sort orders its tracks only.
    val containerOrder = if (isFolderView) {
        BrowseSort.TITLE
    } else {
        effectiveClientSort ?: if (isArtistPage) BrowseSort.TITLE else BrowseSort.ServerDefault
    }
    // A gathered container's rows are ordered off the main thread below, so none is collated here.
    val orderedContainers = remember(browseState.containers, containerOrder, source, gathersContainers) {
        if (gathersContainers) {
            emptyList()
        } else {
            pinFirst(
                browseState.containers,
                { source.supportsPlaylists() && source.isPlaylistsContainer(it.id) },
                containerOrder,
            )
        }
    }
    // A gathered container is ordered below, once, off the main thread; only an ungathered
    // container is reordered here.
    val orderedTracks = remember(browseState.tracks, effectiveClientSort, gatheredSort) {
        if (gatheredSort == null && effectiveClientSort != null) {
            sortNetworkTracks(browseState.tracks, effectiveClientSort)
        } else {
            browseState.tracks
        }
    }

    // A gathered container shows nothing but a running count while its rows arrive, then its
    // whole list in order: the user's client sort when one applies, else [gatheredSort]. That
    // default also orders a partial list (its banner says the list is incomplete), so it is not tied
    // to the completeness gate that governs [clientSortKeys]. The sort runs once, off the main
    // thread (a large library is a long collation), and the ViewModel holds the result with
    // the list it orders. The count shows only until the first ordered list exists; a later
    // sort change keeps the last ordered list on screen, with the foot cog, until the new
    // order is ready, so the list never shows a count again or in two orders at once.
    val gatheredOrder = if (gatheredSort != null && !browseState.isLoading) effectiveClientSort ?: gatheredSort else null
    val heldOrdering = browseState.ordering?.takeIf {
        it.source === loadedTracks && (!gathersContainers || it.containerSource === loadedContainers)
    }
    LaunchedEffect(loadedTracks, loadedContainers, gatheredOrder) {
        val order = gatheredOrder ?: return@LaunchedEffect
        if (gatheredRows == 0 || heldOrdering?.order == order) return@LaunchedEffect
        val ordering = withContext(Dispatchers.Default) {
            val sortedTracks = if (artistsRoot) emptyList() else sortNetworkTracks(loadedTracks, order)
            val sortedContainers = if (gathersContainers) pinFirst(loadedContainers, isPinnedRow, order) else emptyList()
            // The A-Z rail letters: an Artists root's artists, or a tracks root's tracks; an artist's
            // page has no rail.
            val letters = when {
                order != BrowseSort.TITLE || isArtistPage -> emptyMap()
                artistsRoot -> buildLetterIndexMap(sortedContainers.filterNot(isPinnedRow).map { it.title })
                else -> buildLetterIndexMap(sortedTracks.map { it.title })
            }
            GatheredOrdering(
                loadedTracks,
                order,
                sortedTracks,
                letters,
                if (gathersContainers) loadedContainers else null,
                sortedContainers,
            )
        }
        browseViewModel.holdOrdering(ordering)
    }
    val gatheredDone = gatheredSort != null &&
        ((!browseState.isLoading && gatheredRows == 0) || heldOrdering != null)
    val gathering = gatheredSort != null && !gatheredDone
    val sortingGathered = gatheredOrder != null && gatheredRows > 0 && heldOrdering?.order != gatheredOrder
    val displayTracks = when {
        gatheredSort == null -> orderedTracks
        artistsRoot -> emptyList()
        else -> heldOrdering?.sorted.orEmpty()
    }
    val rowState = playRowState(
        kind = rowKind,
        isComplete = browseState.isComplete,
        hasPartialResults = browseState.hasPartialResults,
        hasError = browseState.error != null,
        gathering = gathering,
        trackCount = displayTracks.size,
    )
    // One key per track row, unique even where a list holds a track twice (a playlist may).
    val trackRowKeys = remember(displayTracks) { occurrenceKeys(displayTracks.map { "${it.serverId}:${it.id}" }) }
    // An Artists root shows only its pinned rows until its artists are ordered (all of them once it
    // is done with nothing to order); every other container shows its rows as they arrive.
    val displayContainers = remember(orderedContainers, heldOrdering, loadedContainers, gathersContainers, gatheredDone) {
        when {
            !gathersContainers -> orderedContainers
            heldOrdering != null -> heldOrdering.sortedContainers
            gatheredDone -> loadedContainers
            else -> loadedContainers.filter(isPinnedRow)
        }
    }
    // On a gathered container its own order IS the default, so that choice reads as Default.
    // The label never names an order this container cannot apply.
    val shownSortMode = when {
        gatheredSort != null && sortMode == gatheredSort -> BrowseSort.ServerDefault
        sortMode in (sortCapabilities + clientSortKeys) -> sortMode
        // A folder's menu has no Default entry; its fallback order is Title.
        isFolderView -> BrowseSort.TITLE
        // A container with a default client sort has no Default entry; it shows that sort.
        heldDefaultSort != null -> heldDefaultSort
        else -> BrowseSort.ServerDefault
    }

    val listState = rememberLazyListState()

    // Play Folder (false) or Shuffle Folder (true) while the folder's tree is being gathered, null
    // otherwise. The gather runs in this effect, so leaving the folder cancels it. A fault shows
    // its cause and plays nothing.
    var folderGatherShuffle by remember(currentContainerId) { mutableStateOf<Boolean?>(null) }
    var folderGatherCount by remember(currentContainerId) { mutableStateOf(0) }
    var folderGatherError by remember(currentContainerId) { mutableStateOf<String?>(null) }
    val folderNoTracksNotice = stringResource(R.string.network_browse_folder_no_tracks)
    LaunchedEffect(currentContainerId, folderGatherShuffle) {
        val shuffle = folderGatherShuffle ?: return@LaunchedEffect
        folderGatherCount = 0
        folderGatherError = null
        try {
            when (val result = source.folderTreeTracks(currentContainerId) { folderGatherCount = it }) {
                is FolderTreeResult.Tracks -> {
                    // Play orders the whole tree by file name, as the local folder's Play; a track
                    // the server gave no path for sorts by its title in the same key.
                    val queue = withContext(Dispatchers.Default) {
                        if (shuffle) {
                            result.tracks.shuffled()
                        } else {
                            result.tracks.sortedWith(networkFileNameOrder(albumCollator()))
                        }
                    }
                    if (queue.isEmpty()) folderGatherError = folderNoTracksNotice else onPlayTracks(queue.first(), queue, queueLabel)
                }
                is FolderTreeResult.Failed -> folderGatherError = result.cause
                null -> Unit
            }
        } finally {
            folderGatherShuffle = null
        }
    }

    // A drill or a Back shows the new container from its top. The container last shown is held
    // here, so only a different container resets the list; a republish of the same one leaves
    // the position alone.
    val lastShownContainerId = remember { mutableStateOf(currentContainerId) }
    LaunchedEffect(currentContainerId) {
        if (lastShownContainerId.value != currentContainerId) {
            lastShownContainerId.value = currentContainerId
            listState.scrollToItem(0)
        }
    }

    // Right-edge chrome of an ordered gathered list, by the local Tracks tab's own rule: the A-Z
    // sidebar for an alphabetical order (here, title), the draggable scrollbar for a Recent
    // order, nothing for any other. Never for a list still gathering or re-sorting, and never for a
    // server-paged list (the client lacks its rows).
    val chromeOrder = if (gatheredSort != null && !gathering && !sortingGathered) gatheredOrder else null
    val sidebarOn = chromeOrder == BrowseSort.TITLE && gatheredRows > 50 && !isArtistPage
    val scrollbarOn = chromeOrder == BrowseSort.RECENT && !isArtistPage
    val scrollbarGrabState = remember { mutableStateOf(false) }
    val trackItemsOffset = if (sidebarOn) {
        // Items ahead of the first gathered row: the pinned rows and the one header over the
        // artist rows of an Artists root; on a tracks root also the headed rows with their header,
        // and the TRACKS header.
        val (pinned, headed) = displayContainers.partition(isPinnedRow)
        if (artistsRoot) pinned.size + 1 else pinned.size + (if (headed.isNotEmpty()) 1 + headed.size else 0) + 1
    } else {
        0
    }
    // The letter index was built with the ordering, off the main thread; only the row offset is added here.
    val letterIndexMap = remember(heldOrdering, sidebarOn, trackItemsOffset) {
        if (sidebarOn) {
            heldOrdering?.letterIndex.orEmpty().mapValues { it.value + trackItemsOffset }
        } else {
            emptyMap()
        }
    }
    // The list's right padding follows the order being shown (the held ordering) and the held list,
    // so it changes only when a new order lands, in the frame its overlay appears. 24 dp and 14 dp are local's own
    // sentinels (LibraryScreen.kt ~619).
    val sidebarPadding = gatheredSort != null && heldOrdering?.order == BrowseSort.TITLE && gatheredRows > 50 && !isArtistPage
    val scrollbarPadding = gatheredSort != null && heldOrdering?.order == BrowseSort.RECENT && !isArtistPage
    val scrollbarModifier = remember(scrollbarOn, listState, scrollbarGrabState) {
        if (scrollbarOn) Modifier.lazyVerticalScrollbar(state = listState, grabState = scrollbarGrabState) else Modifier
    }

    // Stale-query reset. Once
    // navigation leaves a search-result container (back-pop already handled
    // by the existing BackHandler/header onBack below -- no new exit
    // mechanism), the half-typed field resets rather than carrying a stale
    // query into whatever non-search container the user lands on next.
    // [LibrarySource.isSearchContainer] is consulted rather than the screen
    // hardcoding any lane's own prefix literal.
    LaunchedEffect(currentContainerId) {
        if (!source.isSearchContainer(currentContainerId)) {
            searchQuery = ""
        }
    }

    val scope = rememberCoroutineScope()

    // Suspend per-row title marquees while the results list is in motion; restore them a
    // short settle window AFTER it stops. Mirrors LibraryScreen's Tracks tab (the local
    // canon reference) — same rememberDebouncedMarqueeActive idiom, same fling-jank
    // rationale (see SongItem's marqueeActive KDoc). The network browse
    // list must not marquee unconditionally while flinging just because it lacks a
    // LazyListState of its own.
    val marqueeActive = rememberDebouncedMarqueeActive(listState)

    // Back: pop container stack if depth > 1; otherwise call onBack to exit screen.
    // `removeAt(lastIndex)`, NOT `removeLast()`:
    // `containerStack` is a SnapshotStateList (a `java.util.List`), and
    // `List.removeLast()` is a `SequencedCollection` default method added in
    // API 35 (Android 15). Compiled against compileSdk 36 the call binds to
    // that platform member, which does not exist on any minSdk 29–34 device →
    // `NoSuchMethodError` on every folder-level back press below API 35. This
    // is the SAME safe idiom the breadcrumb-tap handlers below already use.
    BackHandler(enabled = true) {
        if (containerStack.size > 1) {
            containerStack.removeAt(containerStack.lastIndex)
            onPopContainer()
        } else {
            onClearNavigation()
            onBack()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MatteBlack),
    ) {
        // Canonical header (registry.H1 + H5) — VoxScreenHeader provides lux underline,
        // back affordance, and title typography.
        VoxScreenHeader(
            title = currentTitle,
            onBack = {
                // `removeAt(lastIndex)`, NOT
                // `removeLast()` (API-35 SequencedCollection member; crashes
                // below API 35). See the BackHandler above for the full rationale.
                if (containerStack.size > 1) {
                    containerStack.removeAt(containerStack.lastIndex)
                    onPopContainer()
                } else {
                    onClearNavigation()
                    onBack()
                }
            },
        )

        // The view selector, at the server root only: a lane that offers views
        // shows the local library's selector, with unavailable views greyed in
        // place. A pick replaces the root crumb; the one load effect above then
        // browses the new root.
        val selectedView = currentView
        val showViewSelector = viewOffers.isNotEmpty() && selectedView != null && containerStack.size == 1
        if (showViewSelector && selectedView != null) {
            // The shared strip carries no top inset; this call site supplies the gap.
            Spacer(Modifier.height(voxDims.spacerSm))
            ViewModeSelector(
                viewMode = selectedView,
                onViewModeChanged = { mode ->
                    val offer = viewOffers[mode]
                    if (offer is ViewOffer.Live && mode != selectedView) {
                        currentView = mode
                        onViewChosen(mode)
                        containerStack[0] = Pair(offer.rootContainerId, rootLabel)
                        scope.launch { listState.scrollToItem(0) }
                    }
                },
                gatedReasons = gatedReasons,
            )
        }

        // Search field: hidden per lane
        // rendered ONLY when [LibrarySource.supportsSearch]
        // is true for this [source] and, on a lane that offers views, the held
        // view is not Folders -- DLNA offers no client-facing `Search()`
        // action to negotiate, so it never renders this field at all, rather
        // than a greyed/disabled affordance for an action that does not exist.
        // Explicit-submit via `ImeAction.Search` -- NO
        // debounce, NO per-keystroke re-query; the wire round-trip fires only
        // on submit, via the handler below.
        // A lane that offers views searches within the held view and shows no bar on Folders
        // (as the local library); a lane without views is unchanged.
        val searchView = if (viewOffers.isNotEmpty()) selectedView else null
        if (source.supportsSearch() && searchView != LibraryViewMode.FOLDERS) {
            SearchBar(
                query = searchQuery,
                onQueryChanged = { searchQuery = it },
                placeholder = if (searchView != null) {
                    searchPlaceholderFor(searchView)
                } else {
                    stringResource(R.string.network_browse_search_placeholder)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = voxDims.horizontalPadding,
                        end = voxDims.horizontalPadding,
                        top = if (showViewSelector) 0.dp else voxDims.spacerSm,
                        bottom = voxDims.spacerSm,
                    ),
                imeAction = ImeAction.Search,
                onSubmit = {
                    val trimmed = searchQuery.trim()
                    if (trimmed.isNotEmpty()) {
                        val searchId = if (searchView != null) {
                            source.searchContainerId(trimmed, searchView)
                        } else {
                            source.searchContainerId(trimmed)
                        }
                        val crumb = searchCrumb(searchId, trimmed)
                        // Truncate to the lone root crumb first (same idiom
                        // FolderBreadcrumb's own onRootTap already uses below),
                        // then push the search container as the new leaf (same
                        // idiom ContainerRow's own onClick already uses) -- no
                        // new stack-mutation primitive, and containerStack stays
                        // in lockstep with the VM-hoisted currentNetworkContainerStack
                        // through both the pop and the push, exactly as every
                        // other navigation path on this screen already keeps it.
                        repeat(breadcrumbPopCount(containerStack.size, targetSize = 1)) {
                            containerStack.removeAt(containerStack.lastIndex)
                            onPopContainer()
                        }
                        containerStack.add(crumb)
                        onPushContainer(crumb.first, crumb.second)
                    }
                },
            )
        }

        // Surfaces the full
        // [containerStack] as a [FolderBreadcrumb] trail, reusing the LOCAL
        // canon component (not a forked network
        // breadcrumb) rather than the single current-container title alone.
        // Placement mirrors LibraryScreen's own FolderBrowserContent, which
        // renders below its own screen header (`VoxScreenHeader(title =
        // "LIBRARY")`, a STATIC title) rather than replacing it. This screen's
        // own [VoxScreenHeader] title is NOT static, though — it reads the
        // dynamic `currentTitle` (the current folder's own display name), so
        // the current-folder name renders TWICE once drilled in: once as the
        // header title, once again as the breadcrumb's leaf crumb. This adjacency is a known
        // divergence from local's static-header shape (a design fork on whether the header
        // should go static or the breadcrumb should suppress a leaf that duplicates the
        // header title).
        //
        // The trail is added as its own row directly beneath the header,
        // always rendered (matching local's always-visible "Storage"-at-root
        // behavior; an empty [pathSegments] at the server root still shows
        // the lone, non-tappable root crumb). The
        // sort chip (below) sits on this SAME row, trailing the
        // breadcrumb rather than occupying a row of its own — the breadcrumb
        // takes `Modifier.weight(1f)` so its own internal tail-elision
        // (`FolderBreadcrumb`'s `BoxWithConstraints`) measures against the
        // width actually left over once the chip claims its space.
        //
        // rootLabel is [R.string.network_browse_root_label] ("Browse") — a
        // generic, server-agnostic root label, mirroring local's own generic
        // "Storage" root label. It is NOT a per-server name (no server/share
        // title is threaded here); the network parallel to local's "Storage"
        // is a fixed literal, not a live value read off the connected server.
        //
        // onRootTap/onSegmentTap truncate [containerStack] via repeated
        // [onPopContainer] calls — the SAME idiom the single-pop back button
        // above already uses — so the VM-hoisted `currentNetworkContainerStack`
        // (persisted for tab-switch restore) stays in sync with every crumb
        // tap, not just the back button. onSegmentTap(index) must leave the
        // tapped ancestor as the new leaf: pathSegments[index] corresponds to
        // containerStack[index + 1] (pathSegments excludes the root at index
        // 0), so truncating to size == index + 2 keeps containerStack[0..index+1]
        // — root through the tapped ancestor inclusive — with the ancestor as
        // the new last() (the leaf the rest of this screen reads via
        // `currentContainerId`/`currentTitle`).
        // Geometric Canon registry.L1/L2 (overflow strategy declared, chip+
        // metadata row zone): [FolderBreadcrumb] takes
        // `Modifier.weight(1f)`, ceding all measured width EXCEPT what the
        // sort chip's own intrinsic width claims to its own internal
        // tail-elision (`BoxWithConstraints`); the chip itself is never
        // squeezed — it always renders at its natural size, and the
        // breadcrumb is what narrows/elides as the chip's width varies.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FolderBreadcrumb(
                modifier = Modifier.weight(1f),
                rootLabel = containerStack.firstOrNull()?.second
                    ?: stringResource(R.string.network_browse_title_fallback),
                pathSegments = containerStack.drop(1).map { it.second },
                onRootTap = {
                    repeat(breadcrumbPopCount(containerStack.size, targetSize = 1)) {
                        containerStack.removeAt(containerStack.lastIndex)
                        onPopContainer()
                    }
                },
                onSegmentTap = { index ->
                    repeat(breadcrumbPopCount(containerStack.size, targetSize = index + 2)) {
                        containerStack.removeAt(containerStack.lastIndex)
                        onPopContainer()
                    }
                },
            )

            // The sort control's
            // option list comes SOLELY from [sortCapabilities] (remembered above),
            // the wire-truth-owning lane answers, never a static list or a
            // smuggled boolean flag. An empty set renders NO control at all —
            // the honest answer for album-track containers (authored
            // order), DLNA everywhere, and each lane's own non-sortable sweeps.
            //
            // The visibility guard also
            // admits the CLIENT tier via [shouldShowSortChip] (`NetworkBrowseSort.kt`,
            // extracted for the same testability reason
            // as [gatedClientSortKeys] above): [clientSortKeys] is non-empty
            // exactly when [sortCapabilities] is empty for the SAME container
            // (the two tiers partition, never overlap — see
            // [LibrarySource.clientSortCapabilities]'s own KDoc), so the union
            // it computes is never simultaneously true on both arms; it is
            // "this container has a server-honorable sort" OR "this
            // container has a client-honorable sort," either of which is
            // sufficient to show the control.
            // A gathered container's own order reads as Default, so a chip whose only choice would be
            // Default is not shown.
            // Likewise a container with a held default sort whose only key is that default.
            val sortChoices = (sortCapabilities + clientSortKeys).filter { it != gatheredSort && it != heldDefaultSort }
            if (shouldShowSortChip(sortCapabilities, clientSortKeys) &&
                ((gatheredSort == null && heldDefaultSort == null) || sortChoices.isNotEmpty())
            ) {
                Box(modifier = Modifier.padding(end = voxDims.horizontalPadding)) {
                    VoxChip(
                        selected = false,
                        onClick = { showSortDropdown = true },
                        label = {
                            Text(
                                text = browseSortLabel(shownSortMode),
                                style = MaterialTheme.typography.labelMedium,
                                color = WarmWhiteAccent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Filled.ArrowDropDown,
                                contentDescription = stringResource(R.string.network_browse_sort_content_description),
                                modifier = Modifier.size(voxDims.glyphSm),
                                tint = WarmWhiteAccent.copy(alpha = 0.7f),
                            )
                        },
                    )
                    DropdownMenu(
                        expanded = showSortDropdown,
                        onDismissRequest = { showSortDropdown = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorderSmall(),
                    ) {
                        // ServerDefault first, then the lane's own declared
                        // subset in BrowseSort's own enum order — iterating
                        // ONLY sortCapabilities' returned set (the honesty
                        // gate: never the full BrowseSort vocabulary).
                        //
                        // The option list
                        // unions in [clientSortKeys] as well. A container
                        // is only ever server-tier OR client-tier (never
                        // both, per [LibrarySource.clientSortCapabilities]'s
                        // own partition contract), so this union is simply
                        // whichever of the two sets is non-empty for the
                        // current container — still never the full BrowseSort
                        // vocabulary on either arm.
                        ((if (isFolderView || heldDefaultSort != null) emptyList() else listOf(BrowseSort.ServerDefault)) + (sortCapabilities + clientSortKeys).filter { it != gatheredSort }.sortedBy { it.ordinal }).forEach { mode ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = browseSortLabel(mode),
                                        color = if (mode == shownSortMode) WarmWhiteAccent else SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (mode == shownSortMode) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    if (isFolderView) {
                                        folderSortMode = mode
                                        onFolderSortModeChange(mode)
                                    } else {
                                        viewSortMode = mode
                                        onSortModeChange(mode)
                                    }
                                    showSortDropdown = false
                                },
                            )
                        }
                    }
                }
            }
        }

        // An artist's page, as the local library's: Albums and Tracks tabs (Albums first) and Play
        // All and Shuffle All over the Tracks list. Both start only once the page is whole.
        if (isArtistPage) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    // The 8 dp spacing mirrors ArtistDetailScreen's tab row.
                    .padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VoxChip(
                        selected = artistTab == ArtistPageTab.ALBUMS,
                        onClick = {
                            if (artistTab != ArtistPageTab.ALBUMS) {
                                artistTab = ArtistPageTab.ALBUMS
                                scope.launch { listState.scrollToItem(0) }
                            }
                        },
                        label = { Text("Albums", style = MaterialTheme.typography.labelSmall) },
                    )
                    VoxChip(
                        selected = artistTab == ArtistPageTab.TRACKS,
                        onClick = {
                            if (artistTab != ArtistPageTab.TRACKS) {
                                artistTab = ArtistPageTab.TRACKS
                                scope.launch { listState.scrollToItem(0) }
                            }
                        },
                        label = { Text("Tracks", style = MaterialTheme.typography.labelSmall) },
                    )
                }
                val canPlay = rowState == PlayRowState.ENABLED
                val playTint = if (canPlay) WarmWhiteAccent else WarmWhiteAccent.copy(alpha = 0.38f)
                Row {
                    IconButton(
                        enabled = canPlay,
                        onClick = { onPlayTracks(displayTracks.first(), displayTracks, queueLabel) },
                    ) {
                        Icon(Icons.Filled.PlayArrow, "Play All", tint = playTint)
                    }
                    IconButton(
                        enabled = canPlay,
                        onClick = {
                            val shuffled = displayTracks.shuffled()
                            onPlayTracks(shuffled.first(), shuffled, queueLabel)
                        },
                    ) {
                        Icon(Icons.Filled.Shuffle, "Shuffle All", tint = playTint)
                    }
                }
            }
        }

        // A Tracks view or an album page: Play All and Shuffle All over its tracks, shown greyed from the
        // start of the load (and while the list holds a partial result), lit once the list is whole, and
        // dropped when the list ends in an error or completes empty.
        if ((rowKind == PlayRowKind.TRACKS_VIEW || rowKind == PlayRowKind.ALBUM_PAGE) &&
            rowState != PlayRowState.HIDDEN
        ) {
            PlayAllRow(
                text = if (displayTracks.isEmpty()) "" else trackCountText(displayTracks.size),
                enabled = rowState == PlayRowState.ENABLED,
                playDescription = "Play All",
                shuffleDescription = "Shuffle All",
                onPlay = { onPlayTracks(displayTracks.first(), displayTracks, queueLabel) },
                onShuffle = {
                    val shuffled = displayTracks.shuffled()
                    onPlayTracks(shuffled.first(), shuffled, queueLabel)
                },
            )
        }

        // A folder listing below the root that holds tracks or subfolders: Play Folder and Shuffle
        // Folder over its whole tree (own tracks, then each subfolder's, gathered from the lane),
        // as the local Folders header; disabled until the listing is whole and while gathering.
        if (source.isFolderListing(currentContainerId) && containerStack.size > 1 &&
            (displayTracks.isNotEmpty() || browseState.containers.isNotEmpty())
        ) {
            val gatherCount = folderGatherCount
            val canPlayFolder = canPlayTracks(
                isComplete = browseState.isComplete,
                hasPartialResults = browseState.hasPartialResults,
                gathering = gathering,
                hasTracks = displayTracks.isNotEmpty() || browseState.containers.isNotEmpty(),
            ) && folderGatherShuffle == null
            PlayAllRow(
                text = if (folderGatherShuffle != null) {
                    stringResource(R.string.network_browse_tracks_gathering, NumberFormat.getIntegerInstance().format(gatherCount))
                } else {
                    trackCountText(displayTracks.size)
                },
                enabled = canPlayFolder,
                playDescription = "Play folder",
                shuffleDescription = "Shuffle folder",
                onPlay = { folderGatherShuffle = false },
                onShuffle = { folderGatherShuffle = true },
            )
            folderGatherError?.let { cause ->
                Text(
                    text = cause,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }

        // Partial-results warning banner. Copy rendered directly
        // (no "Incomplete results:" prefix) per charter honest-copy requirement.
        val partialErrorCause = browseState.partialError
        // A search the lane ended with a cause and no results shows that cause once, as the
        // centred line below, so the banner skips it.
        val searchEndedWithCauseOnly = browseState.hasPartialResults &&
            browseState.tracks.isEmpty() && browseState.containers.isEmpty() &&
            source.isSearchContainer(currentContainerId)
        if (browseState.hasPartialResults && partialErrorCause != null && !searchEndedWithCauseOnly) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f))
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(voxDims.glyphSm),
                )
                Spacer(Modifier.width(voxDims.spacerSm))
                Text(
                    text = partialErrorCause,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        when {
            // Loading with no items yet — Cogitating Sigil, the house content-being-
            // fetched idiom (same full-screen usage as
            // LibraryScreen's scan state). Row-family parity: a network browse
            // must read as the SAME family as a local library load — no Material
            // spinner on one arm and a sigil on the other.
            browseState.isLoading && browseState.tracks.isEmpty() && browseState.containers.isEmpty() -> {
                CogitatingSigil(modifier = Modifier.fillMaxSize())
            }

            // Auth error
            browseState.isAuthError -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(voxDims.glyphXl),
                        )
                        Spacer(Modifier.height(voxDims.spacerSm))
                        Text(
                            text = stringResource(R.string.network_browse_auth_required),
                            style = MaterialTheme.typography.bodyMedium,
                            color = SoftWhite,
                        )
                        browseState.authRealm?.let { realm ->
                            Spacer(Modifier.height(voxDims.spacerXs))
                            Text(
                                text = stringResource(R.string.network_browse_auth_realm, realm),
                                style = MaterialTheme.typography.bodySmall,
                                color = DimWhite,
                            )
                        }
                    }
                }
            }

            // Non-auth error (total failure): render cause directly (no prefix wrapper).
            browseState.error != null && !browseState.isAuthError -> {
                val errorCause = browseState.error ?: ""
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(voxDims.glyphXl),
                        )
                        Spacer(Modifier.height(voxDims.spacerSm))
                        Text(
                            text = errorCause,
                            style = MaterialTheme.typography.bodyMedium,
                            color = SoftWhite,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
                        )
                    }
                }
            }

            // A search the lane ended with a cause and no results: the cause stands alone,
            // without the empty-search line (the search never completed).
            searchEndedWithCauseOnly -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = browseState.partialError ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                    )
                }
            }

            // Completed with 0 items — explicit empty state (charter.§I.1).
            // A zero-hit SEARCH result gets
            // its own truthful copy, distinct from the ordinary folder-empty
            // string: "no matches for this query" is a different claim from
            // "this location holds nothing," and conflating them risks a
            // listener concluding the server/library is broken rather than
            // refining their search. A zero-playlist server gets
            // its own truthful copy too,
            // distinct from BOTH siblings: "this server holds no playlists"
            // is neither "no matches for this query" nor "this location
            // holds nothing" (the latter reads as a library/scan fault on a
            // folder that is empty by construction, not by accident).
            browseState.isComplete && browseState.tracks.isEmpty() && browseState.containers.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(
                            when {
                                source.isSearchContainer(currentContainerId) -> R.string.network_browse_search_empty
                                source.isPlaylistsContainer(currentContainerId) -> R.string.network_browse_playlists_empty
                                else -> R.string.network_browse_empty
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                    )
                }
            }

            // Results (may still be loading more pages)
            else -> Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        end = when {
                            sidebarPadding -> 24.dp
                            scrollbarPadding -> 14.dp
                            else -> 0.dp
                        },
                    ),
                    modifier = Modifier.fillMaxSize().then(scrollbarModifier),
                ) {
                    // Container rows (on an artist's page, the Albums tab)
                    if (browseState.containers.isNotEmpty() && (!isArtistPage || artistTab == ArtistPageTab.ALBUMS)) {
                        val containersHeader = source.containersHeader(currentContainerId)
                        // Under a non-folder header the pinned playlists row sits above the
                        // header, which then heads only the remaining containers.
                        val (pinnedRows, headedRows) =
                            if (containersHeader == ContainersHeader.FOLDERS && gatheredSort == null &&
                                !source.isFolderListing(currentContainerId)
                            ) {
                                Pair(emptyList(), displayContainers)
                            } else {
                                displayContainers.partition { source.supportsPlaylists() && source.isPlaylistsContainer(it.id) }
                            }
                        items(pinnedRows, key = { it.id }) { container ->
                            ContainerRow(
                                container = container,
                                marqueeActive = marqueeActive,
                                onClick = {
                                    containerStack.add(Pair(container.id, container.title))
                                    onPushContainer(container.id, container.title)
                                },
                            )
                        }
                        if (headedRows.isNotEmpty()) item {
                            Text(
                                text = stringResource(
                                    when (containersHeader) {
                                        ContainersHeader.FOLDERS -> R.string.network_browse_containers_header
                                        ContainersHeader.ALBUMS -> R.string.network_browse_albums_header
                                        ContainersHeader.ARTISTS -> R.string.network_browse_artists_header
                                        ContainersHeader.LIBRARIES -> R.string.network_browse_libraries_header
                                    },
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                                color = DimWhite,
                                modifier = Modifier.padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                            )
                        }
                        // No per-row divider (row-family parity): the local
                        // Tracks tab draws none, so network rows draw none.
                        //
                        // Renders
                        // [displayContainers] (the client-tier-reordered
                        // list), not `browseState.containers` directly; both
                        // are the same set of items, only [displayContainers]
                        // may hold them in a different order.
                        val headedRowKeys = occurrenceKeys(headedRows.map { it.id })
                        itemsIndexed(headedRows, key = { index, _ -> headedRowKeys[index] }) { _, container ->
                            ContainerRow(
                                container = container,
                                marqueeActive = marqueeActive,
                                onClick = {
                                    containerStack.add(Pair(container.id, container.title))
                                    onPushContainer(container.id, container.title)
                                },
                            )
                        }
                    }

                    // A gathered root that completed with no tracks says so under its pinned rows, on a
                    // lane whose tracks root lists no songs of its own.
                    if (browseState.isComplete && browseState.tracks.isEmpty() && gatheredSort != null && !gathersContainers && !isArtistPage &&
                        !source.isSearchContainer(currentContainerId) && source.tracksRootIsSearchOnly()
                    ) {
                        item {
                            Text(
                                text = stringResource(R.string.network_browse_tracks_search_only),
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite,
                                modifier = Modifier.padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                            )
                        }
                    }

                    // An artist's page that completed with songs but no albums says so on its Albums tab.
                    if (isArtistPage && artistTab == ArtistPageTab.ALBUMS && browseState.isComplete &&
                        browseState.containers.isEmpty() && browseState.tracks.isNotEmpty()
                    ) {
                        item {
                            Text(
                                text = stringResource(R.string.network_browse_artist_no_albums),
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite,
                                modifier = Modifier.padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                            )
                        }
                    }

                    // An Artists root that completed with no artists says so under its pinned rows.
                    if (browseState.isComplete && artistsRoot && gatheredRows == 0) {
                        item {
                            Text(
                                text = stringResource(R.string.network_browse_artists_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite,
                                modifier = Modifier.padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                            )
                        }
                    }

                    // A gathered container shows only the count of what it has gathered so far (on an
                    // artist's page, under both tabs).
                    if (gathering) {
                        item {
                            Text(
                                text = stringResource(
                                    if (artistsRoot) R.string.network_browse_artists_gathering else R.string.network_browse_tracks_gathering,
                                    NumberFormat.getIntegerInstance().format(gatheredRows),
                                ),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = DimWhite,
                                modifier = Modifier
                                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }

                    // Track rows (on an artist's page, the Tracks tab)
                    if (displayTracks.isNotEmpty() && (!isArtistPage || artistTab == ArtistPageTab.TRACKS)) {
                        item {
                            Text(
                                text = stringResource(R.string.network_browse_tracks_header),
                                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                                color = DimWhite,
                                modifier = Modifier.padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                            )
                        }
                        // No per-row divider (row-family parity; see container
                        // rows above; the local Tracks tab is the reference).
                        //
                        // Renders
                        // [displayTracks] (the client-tier-reordered list),
                        // not `browseState.tracks` directly.
                        itemsIndexed(displayTracks, key = { index, _ -> trackRowKeys[index] }) { index, track ->
                            // Shared TrackRow over the
                            // LOCAL canon. The
                            // explicit 48dp heightIn floor (Geometric Canon II.5, defense in
                            // depth) is a network-only additive modifier — the local SongItem
                            // call sites pass no such modifier, so this does not alter local
                            // row height (TrackRow's canon body is unchanged either way; the
                            // floor only matters if content ever measures under 48dp).
                            // onLongClick = null: the songId=0L context-gesture wall — network
                            // rows get navigation-only tap, no long-press slot at all.
                            //
                            // The enqueued
                            // list passed to [onNetworkTrackTap] is
                            // [displayTracks] (the DISPLAYED order), not the
                            // raw `browseState.tracks`: the playback queue
                            // this tap seeds must match what the listener
                            // actually sees on screen, not the as-loaded
                            // server order underneath a client reorder.
                            TrackRow(
                                model = track.toTrackRowModel(isPlaying = track.uri == currentPlayingUri),
                                onClick = { onNetworkTrackTap(track, displayTracks, index, queueLabel) },
                                onLongClick = null,
                                marqueeActive = marqueeActive,
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }

                    // Working indicator (non-blocking — the rows shown stay as they are): more pages
                    // are arriving, or a gathered list is being put in a new order.
                    // Cogitating Sigil, inline-sized: the house content-being-fetched idiom
                    // (row-family parity — no Material spinner on the network arm).
                    // Bucket choice: glyphMd (C 18 / R 20 / L 22) is the nearest glyph token
                    // to the prior 24.dp compact-inline intent (glyphLg's 36-44dp empty-state
                    // hero class would dominate the list foot); it also harmonizes the cog
                    // with the row-leading glyphs scrolling past it in the same list.
                    if (browseState.isLoading || sortingGathered) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(voxDims.horizontalPadding),
                                contentAlignment = Alignment.Center,
                            ) {
                                // showLabel = false: the inline list-foot slot renders the
                                // cog alone — no dots ticker captioning every
                                // page fetch.
                                CogitatingSigil(size = voxDims.glyphMd, showLabel = false)
                            }
                        }
                    }
                }
                if (sidebarOn && letterIndexMap.isNotEmpty()) {
                    FastScrollSidebar(
                        letterIndexMap = letterIndexMap,
                        listState = listState,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
                if (scrollbarOn) {
                    LazyVerticalScrollbarOverlay(state = listState, isGrabbing = scrollbarGrabState)
                }
            }
        }
    }
}

/** The tabs of an artist's page, Albums first, as the local library's artist page. */
private enum class ArtistPageTab { ALBUMS, TRACKS }

/**
 * One list key per id in [ids], unique within the list: an id's first occurrence keeps it, a later
 * occurrence of the same id takes its occurrence number as well, so a list holding one row twice has no
 * duplicate key. The keys depend only on the ids and their order.
 */
internal fun occurrenceKeys(ids: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return ids.map { id ->
        val n = seen.merge(id, 1, Int::plus)!!
        if (n == 1) id else "$id#${n - 1}"
    }
}

/**
 * Pure seed
 * construction extracted from `ContentDirectoryBrowseScreen`'s `containerStack`
 * `remember` block so the root-prepend invariant is JVM-unit-testable. Prepends
 * the local-only synthetic root ([rootContainerId], [rootLabel]) to
 * [initialContainerStack] UNCONDITIONALLY: fresh entry (`initialContainerStack`
 * empty) yields `[root]`, tab-switch restore (`initialContainerStack` holding
 * the VM-hoisted `currentNetworkContainerStack` children) yields
 * `[root, ...children]`. No branch is needed: omitting the root on the restore path
 * would render the first drilled child as the root, because the VM's own stack never
 * carries it (see
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.pushNetworkContainer],
 * the sole appender, called only on drill-into-child).
 */
internal fun buildBreadcrumbSeed(
    initialContainerStack: List<NetworkContainerCrumb>,
    rootContainerId: String,
    rootLabel: String,
): List<Pair<String, String>> =
    listOf(Pair(rootContainerId, rootLabel)) +
        initialContainerStack.map { Pair(it.containerId, it.displayName) }

/**
 * Pure
 * list-math extracted from the [FolderBreadcrumb] `onRootTap`/`onSegmentTap`
 * handlers above so the truncation arithmetic is JVM-unit-testable without a
 * Compose harness. Plain-Kotlin list math that happens to be reachable only
 * from a composable still gets an executed test: this function has no Compose
 * dependency and takes no VM. Mirrors the
 * [com.voxmachinaaudio.player.ui.components.computeVisibleStartIndex]
 * extraction precedent (pure function, no Compose, no VM) rather than
 * inventing a new discharge shape.
 *
 * Returns how many times `containerStack.removeAt(containerStack.lastIndex)`
 * (paired 1:1 with an [onPopContainer] call at each call site) must fire to
 * shrink a stack of size [currentSize] down to [targetSize]. Never negative —
 * a [targetSize] at or above [currentSize] means there is nothing to pop.
 *
 * `onRootTap` calls this with `targetSize = 1` (truncate to the lone root
 * crumb). `onSegmentTap(index)` calls this with `targetSize = index + 2`
 * (`pathSegments[index]` corresponds to `containerStack[index + 1]` since
 * `pathSegments` excludes the root at index 0; truncating to size ==
 * `index + 2` keeps `containerStack[0..index + 1]` — root through the tapped
 * ancestor inclusive — with the ancestor as the new `last()`).
 */
internal fun breadcrumbPopCount(currentSize: Int, targetSize: Int): Int =
    (currentSize - targetSize).coerceAtLeast(0)

/**
 * Pure query -> (containerId,
 * displayName) crumb construction, extracted so the mapping is
 * JVM-unit-testable without a Compose harness (pure logic gets an executed
 * test, not just a source-grep pin) — mirrors
 * [buildBreadcrumbSeed]/[breadcrumbPopCount]'s own extraction precedent
 * immediately above). [searchId] is the caller's own [LibrarySource.searchContainerId]
 * output (this function takes no [LibrarySource] itself and stays pure) — the
 * label alone is this function's own construction, `"Search: $query"`,
 * pushed as the new leaf crumb so the breadcrumb trail reads "Browse /
 * Search: <query>" (a global search, not scoped under whatever folder the
 * search was launched from — the stack is truncated to the root before this
 * crumb is pushed, see the search-submit handler above).
 */
internal fun searchCrumb(searchId: String, query: String): Pair<String, String> =
    searchId to "Search: $query"

/**
 * Display label for a [BrowseSort] value in the sort control —
 * mirrors [LibraryScreen]'s own `trackSortLabel` idiom (elevated register,
 * no protocol vocabulary), adapted to [BrowseSort]'s own lane-neutral
 * vocabulary rather than the local [com.voxmachinaaudio.player.data.SortMode] one.
 *
 * Resolved via [stringResource], like the adjacent sort-icon content description
 * ([R.string.network_browse_sort_content_description]); no label here is hardcoded English.
 * `@Composable` because
 * [stringResource] requires composition; both call sites already run inside
 * composable scope.
 */
@Composable
private fun browseSortLabel(mode: BrowseSort): String = stringResource(
    when (mode) {
        BrowseSort.ServerDefault -> R.string.network_browse_sort_default
        BrowseSort.TITLE -> R.string.network_browse_sort_title
        BrowseSort.ARTIST -> R.string.network_browse_sort_artist
        BrowseSort.ALBUM -> R.string.network_browse_sort_album
        BrowseSort.ALBUM_ARTIST -> R.string.network_browse_sort_album_artist
        BrowseSort.FILENAME -> R.string.network_browse_sort_filename
        BrowseSort.TRACK -> R.string.network_browse_sort_track
        BrowseSort.RECENT -> R.string.network_browse_sort_recent
        BrowseSort.OLDEST -> R.string.network_browse_sort_oldest
    },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContainerRow(
    container: NetworkContainer,
    marqueeActive: Boolean,
    onClick: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 48dp touch-target floor per Geometric Canon II.5 — visual padding alone
            // (~44dp at font-scale 1.0) falls short of the floor.
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Folder,
            contentDescription = null,
            tint = DimWhite,
            modifier = Modifier.size(voxDims.glyphMd),
        )
        Spacer(Modifier.width(voxDims.spacerSm))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = container.title,
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // Long names scroll while the list rests, as a track row's title does.
                modifier = if (marqueeActive) Modifier.basicMarquee(iterations = Int.MAX_VALUE) else Modifier,
            )
            container.childCount?.let { count ->
                Text(
                    text = "$count ${if (count == 1) "item" else "items"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
        }
        Icon(
            imageVector = Icons.Default.Folder,
            contentDescription = null,
            tint = DimWhite.copy(alpha = 0.4f),
            modifier = Modifier.size(voxDims.glyphSm),
        )
    }
}

/**
 * The browse route while the saved view choice is still being read (a browse restored after
 * process death, before the playback service has bound): the canonical header with its back
 * affordance and a working indicator, so the route is never blank and Back still leaves it.
 * [onBack] leaves the browse as the screen's own back from its root does.
 */
@Composable
fun ContentDirectoryBrowseWaiting(onBack: () -> Unit) {
    BackHandler(enabled = true, onBack = onBack)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MatteBlack),
    ) {
        VoxScreenHeader(
            title = stringResource(R.string.network_browse_root_label),
            onBack = onBack,
        )
        CogitatingSigil(modifier = Modifier.fillMaxSize())
    }
}

/**
 * Route wrapper that resolves the [LibrarySource] from the ViewModel's
 * [networkSources] list by [serverId] and delegates to [ContentDirectoryBrowseScreen].
 *
 * If the source is not found (server disappeared after navigation was initiated),
 * renders an honest error state per charter.§I.1.
 *
 * @param networkSources Current live list of network sources from the ViewModel.
 * @param serverId Server UUID from the NavHost route argument.
 * @param containerId Initial container ID from the NavHost route argument.
 * @param onBack NavController pop-back callback.
 * @param onNetworkTrackTap Forwards to ViewModel's [onNetworkTrackTap]. Receives the tapped
 *   track, the full container track list, the tapped row's position in it and the queue's scope label.
 * @param initialContainerStack Persisted container breadcrumb stack from the ViewModel.
 *   Passed on entry to restore the drill-in position after a tab switch.
 * @param onPushContainer Called when the user drills into a container; ViewModel persists the crumb.
 * @param onPopContainer Called when the user presses back within the container stack.
 * @param onClearNavigation Called when the user back-navigates past the root container.
 * @param currentPlayingUri Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its
 *   KDoc.
 * @param initialSortMode Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its
 *   KDoc.
 * @param onSortModeChange Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its
 *   KDoc.
 * @param initialFolderSortMode Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its
 *   KDoc.
 * @param onFolderSortModeChange Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its
 *   KDoc.
 * @param initialViewMode Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its KDoc.
 * @param heldViewMode Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its KDoc.
 * @param onViewHeld Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its KDoc.
 * @param onViewChosen Forwarded verbatim to [ContentDirectoryBrowseScreen] — see its KDoc.
 */
@Composable
fun ContentDirectoryBrowseRoute(
    networkSources: List<LibrarySource>,
    serverId: String,
    containerId: String,
    onBack: () -> Unit,
    onNetworkTrackTap: (NetworkTrack, List<NetworkTrack>, Int, String?) -> Unit,
    initialContainerStack: List<NetworkContainerCrumb> = emptyList(),
    onPushContainer: (containerId: String, displayName: String) -> Unit = { _, _ -> },
    onPopContainer: () -> Unit = {},
    onClearNavigation: () -> Unit = {},
    currentPlayingUri: String? = null,
    initialSortMode: BrowseSort = BrowseSort.ServerDefault,
    onSortModeChange: (BrowseSort) -> Unit = {},
    initialFolderSortMode: BrowseSort = BrowseSort.TITLE,
    onFolderSortModeChange: (BrowseSort) -> Unit = {},
    initialViewMode: LibraryViewMode = LibraryViewMode.ALBUMS,
    heldViewMode: LibraryViewMode? = null,
    onViewHeld: (LibraryViewMode) -> Unit = {},
    onViewChosen: (LibraryViewMode) -> Unit = {},
    onPlayTracks: (NetworkTrack, List<NetworkTrack>, String?) -> Unit = { first, queue, label -> onNetworkTrackTap(first, queue, 0, label) },
) {
    val voxDims = LocalVoxDimensions.current
    val source = networkSources.find { it.serverId == serverId }
    if (source == null) {
        // This branch is
        // reachable through a real race (the server's SSDP byebye landing in the
        // navigation window between tap and first frame), so it must not render a
        // bare box: it carries the canonical header, an on-screen back affordance and a
        // BackHandler, matching every sibling error
        // state on this screen, for exactly the user least likely to know
        // gesture navigation. Same registry.H1/H5 treatment as the main screen.
        BackHandler { onClearNavigation(); onBack() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MatteBlack),
        ) {
            VoxScreenHeader(
                title = stringResource(R.string.network_browse_title_fallback),
                onBack = { onClearNavigation(); onBack() },
            )
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(voxDims.glyphXl),
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                    Text(
                        text = stringResource(R.string.network_browse_server_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = SoftWhite,
                    )
                }
            }
        }
        return
    }
    ContentDirectoryBrowseScreen(
        source = source,
        rootContainerId = containerId,
        onBack = onBack,
        onNetworkTrackTap = onNetworkTrackTap,
        initialContainerStack = initialContainerStack,
        onPushContainer = onPushContainer,
        onPopContainer = onPopContainer,
        onClearNavigation = onClearNavigation,
        currentPlayingUri = currentPlayingUri,
        initialSortMode = initialSortMode,
        onSortModeChange = onSortModeChange,
        initialFolderSortMode = initialFolderSortMode,
        onFolderSortModeChange = onFolderSortModeChange,
        initialViewMode = initialViewMode,
        heldViewMode = heldViewMode,
        onViewHeld = onViewHeld,
        onViewChosen = onViewChosen,
        onPlayTracks = onPlayTracks,
    )
}


/**
 * Renders the browse error empty-state centered column as it appears for a non-auth
 * total-failure path. Used by Compose preview tooling.
 */
@Composable
private fun BrowseErrorEmptyStatePreviewContainer(
    cause: String,
    isAuth: Boolean = false,
    realm: String? = null,
) {
    com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier.fillMaxSize()
                .background(MatteBlack),
            contentAlignment = Alignment.Center,
        ) {
            if (isAuth) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.network_browse_auth_required),
                        style = MaterialTheme.typography.bodyMedium,
                        color = SoftWhite,
                    )
                    realm?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.network_browse_auth_realm, it),
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite,
                        )
                    }
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = cause,
                        style = MaterialTheme.typography.bodyMedium,
                        color = SoftWhite,
                    )
                }
            }
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(name = "Browse Error — AuthRequired (no realm)", showBackground = false)
@Composable
private fun PreviewBrowseErrorAuthRequired() {
    BrowseErrorEmptyStatePreviewContainer(
        cause = com.voxmachinaaudio.player.network.content.BrowseOutcome.AUTH_REQUIRED_USER_COPY,
        isAuth = true,
    )
}

@androidx.compose.ui.tooling.preview.Preview(name = "Browse Error — AuthRequired (with realm)", showBackground = false)
@Composable
private fun PreviewBrowseErrorAuthRequiredWithRealm() {
    BrowseErrorEmptyStatePreviewContainer(
        cause = com.voxmachinaaudio.player.network.content.BrowseOutcome.AUTH_REQUIRED_USER_COPY,
        isAuth = true,
        realm = "media@local.example.com",
    )
}

@androidx.compose.ui.tooling.preview.Preview(name = "Browse Error — NetworkError (unreachable)", showBackground = false)
@Composable
private fun PreviewBrowseErrorNetworkError() {
    BrowseErrorEmptyStatePreviewContainer(
        cause = "Network error — server unreachable or timed out.",
    )
}

@androidx.compose.ui.tooling.preview.Preview(name = "Browse Error — SOAP Fault (server error 501)", showBackground = false)
@Composable
private fun PreviewBrowseErrorFault() {
    BrowseErrorEmptyStatePreviewContainer(
        cause = "Action failed on server",
    )
}

@androidx.compose.ui.tooling.preview.Preview(name = "Browse Partial Error — footer band", showBackground = false)
@Composable
private fun PreviewBrowsePartialError() {
    com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme {
        Column(
            modifier = Modifier.fillMaxSize()
                .background(MatteBlack),
        ) {
            // Simulated partial-results banner
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Some entries couldn't be loaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = "(partial track list would appear here)",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

/** "N tracks", with the singular for one. */
private fun trackCountText(count: Int): String = "$count track${if (count == 1) "" else "s"}"

/**
 * A row of a track count and two icons, Play and Shuffle, lit while [enabled] and greyed otherwise. The
 * Play folder row and the Play All row of a Tracks view and an album page share it.
 */
@Composable
private fun PlayAllRow(
    text: String,
    enabled: Boolean,
    playDescription: String,
    shuffleDescription: String,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val tint = if (enabled) WarmWhiteAccent else WarmWhiteAccent.copy(alpha = 0.38f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = voxDims.horizontalPadding + 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        IconButton(enabled = enabled, onClick = onPlay) {
            Icon(Icons.Filled.PlayArrow, playDescription, tint = tint, modifier = Modifier.size(20.dp))
        }
        IconButton(enabled = enabled, onClick = onShuffle) {
            Icon(Icons.Filled.Shuffle, shuffleDescription, tint = tint, modifier = Modifier.size(20.dp))
        }
    }
}
