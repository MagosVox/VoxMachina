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
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NavigateBefore
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.voxmachinaaudio.player.ui.screens.library.LibrarySubTab
import com.voxmachinaaudio.player.ui.screens.library.StreamingLibraryContent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.ArtistSummary
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.data.FacetCounts
import com.voxmachinaaudio.player.data.articleAwareSortKey
import com.voxmachinaaudio.player.data.effectiveAlbumArtist
import com.voxmachinaaudio.player.data.normalizedDiscNumber
import com.voxmachinaaudio.player.data.matchesArtist
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import com.voxmachinaaudio.player.ui.components.FidelityStamp
import com.voxmachinaaudio.player.ui.components.LazyVerticalScrollbarOverlay
import com.voxmachinaaudio.player.ui.components.lazyVerticalScrollbar
import com.voxmachinaaudio.player.ui.components.DateAddedBucket
import com.voxmachinaaudio.player.ui.components.DurationBucket
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.components.LossyLossless
import com.voxmachinaaudio.player.ui.components.SectionedSieveDialog
import com.voxmachinaaudio.player.ui.components.VoxCheckboxRow
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import com.voxmachinaaudio.player.ui.components.FolderBreadcrumb
import com.voxmachinaaudio.player.ui.components.SearchBar
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.components.SongItem
import com.voxmachinaaudio.player.ui.components.TrackContextMenu
import com.voxmachinaaudio.player.ui.components.resolveContextMenuAlbumSongs
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.formatLabel
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/**
 * Predicate gating the Cogitating Sigil (scanning state) over the empty-library state.
 * Permission dominates: when media permission is denied the user must see the recovery CTA,
 * not the cog. Extracted as a top-level pure function for JVM unit-test coverage of I11.
 */
internal fun shouldShowScanning(hasMediaPermission: Boolean, isScanning: Boolean): Boolean =
    hasMediaPermission && isScanning

/**
 * Library screen — full music collection.
 *
 * Features: sort, search, section headers (Artist/Album/Folder), selection mode,
 * fast scroll (A-Z sidebar), playing indicator, permission prompt.
 */
@Composable
fun LibraryScreen(
    songs: List<Song>,
    /**
     * Toggle-aware full library feed — used as the `allSongs` denominator for sibling-tab
     * Play All actions (Artists, Albums). Distinct from [songs] which is the post-filter,
     * post-search, post-sort Tracks-tab display list.
     *
     * UX-consistency rationale: sibling-tab Play All operates on the user's declared dedup
     * posture (toggle-aware), not on the Tracks-tab filter or search state. This ensures that
     * "Play All" on an artist returns the complete artist catalogue regardless of any filter
     * the user may have active on the Tracks tab. Incidentally closes a latent search-bleed
     * inconsistency in earlier behavior.
     */
    libraryFeedSongs: List<Song>,
    currentPlayingUri: String?,
    sortMode: SortMode,
    onSortModeChanged: (SortMode) -> Unit,
    onSongTap: (Song, List<Song>) -> Unit,
    onSongLongPress: (Song) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onPlaySelected: ((List<Song>) -> Unit)? = null,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    searchQuery: String = "",
    onSearchQueryChanged: ((String) -> Unit)? = null,
    hasMediaPermission: Boolean = true,
    libraryScanCompleted: Boolean = false,
    isScanning: Boolean = false,
    onGrantAndRescan: (() -> Unit)? = null,
    viewMode: LibraryViewMode = LibraryViewMode.TRACKS,
    onViewModeChanged: (LibraryViewMode) -> Unit = {},
    artists: List<ArtistSummary> = emptyList(),
    /** Album-artist roster. Mirrors [artists]. */
    albumArtists: List<ArtistSummary> = emptyList(),
    albums: List<AlbumSummary> = emptyList(),
    onArtistTap: (String) -> Unit = {},
    /**
     * Facet-aware album-artist tap handler.
     * Distinct from [onArtistTap] so the caller can append the `?facet=albumArtist`
     * nav-arg for the drill-in to resolve against [Song.effectiveAlbumArtist] rather
     * than raw [Song.artist].
     */
    onAlbumArtistTap: (String) -> Unit = {},
    onAlbumTap: (Long) -> Unit = {},
    tracksUiModel: TracksUiModel = TracksUiModel.EMPTY,
    folderTree: List<FolderNode> = emptyList(),
    folderNavStack: List<String> = emptyList(),
    currentFolderNode: FolderNode? = null,
    onNavigateIntoFolder: (String) -> Unit = {},
    onNavigateFolderUp: () -> Unit = {},
    onNavigateFolderToRoot: () -> Unit = {},
    onNavigateFolderTo: (String) -> Unit = {},
    onPlayFolder: (List<Song>) -> Unit = {},
    onShuffleFolder: (List<Song>) -> Unit = {},
    folderSortMode: SortMode = SortMode.TITLE,
    onFolderSortModeChanged: (SortMode) -> Unit = {},
    logicalViewEnabled: Boolean = false,
    onLogicalViewToggle: (Boolean) -> Unit = {},
    showLogicalViewToggle: Boolean = false,
    filterState: FilterState = FilterState(),
    onFilterPillTap: () -> Unit = {},
    /** Stable snapshot from viewModel.dialogDraftState — non-null only while filter dialog is open. */
    dialogDraft: FilterState? = null,
    onFilterDialogApply: (FilterState) -> Unit = {},
    onFilterDialogDismiss: () -> Unit = {},
    /** Called by "Clear all" CTA in FilterEmptyState. Should reset committed filterState to empty. */
    onClearAllFilters: () -> Unit = {},
    /** Live facet counts from FacetQueryHelper — null while dialog is closed. */
    facetCounts: FacetCounts? = null,
    /**
     * When true, render the modal onboarding card
     * instead of the song list — regardless of MediaStore row count. True when no
     * `LibraryRoot` grants have been recorded yet.
     */
    requiresGrant: Boolean = false,
    /**
     * Invoked by the grant dialog with `(uri, displayName, authority)` on successful
     * picker return. Caller wires this to the ViewModel's 3-arg `onLibraryRootGranted`
     * so the DAO write runs on viewModelScope (survives dialog dismissal mid-flight).
     */
    onLibraryRootGranted: (uri: String, displayName: String, authority: String) -> Unit = { _, _, _ -> },
    /** When `true`, the Artists-tab sort key strips a leading "The" article (only "The": "A"/"An" stripping
     *  was user-surprising for genuinely-A-prefixed band identities). Display names untouched
     *  everywhere. */
    stripArticleOnArtistSort: Boolean = false,
    // Network sources plumbed into the Streaming sub-tab.
    // Parameters kept on LibraryScreen (not inlined) — consumed by StreamingLibraryContent.
    // The list is List<NetworkServerRow> — see StreamingLibraryContent's own param KDoc (zero-enrollment
    // rendering is byte-identical to the prior List<LibrarySource> shape).
    networkSources: List<com.voxmachinaaudio.player.network.library.NetworkServerRow> = emptyList(),
    onNetworkSourceTap: (LibrarySource) -> Unit = {},
    scanStatus: com.voxmachinaaudio.player.network.discovery.ScanStatus =
        com.voxmachinaaudio.player.network.discovery.ScanStatus.Idle(null),
    onRescan: () -> Unit = {},
    // Refcounted discovery session.
    // Acquired while the Streaming sub-tab is selected; released when the user
    // leaves it (or this screen leaves composition). Null in previews/tests —
    // the Streaming sub-tab then renders without driving discovery.
    browseSession: com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession? = null,
    modifier: Modifier = Modifier,
) {
    // Onboarding dialog overlay. When no SAF
    // grants exist we surface the grant dialog as a Material3 modal — but we do
    // NOT gate the rest of the screen behind it. The user can dismiss, see the
    // normal empty-library state, and navigate freely to other tabs. The
    // dialog re-arms on a revoke-all transition via `remember(requiresGrant)`.
    var grantDialogVisible by remember(requiresGrant) { mutableStateOf(requiresGrant) }
    if (requiresGrant && grantDialogVisible) {
        com.voxmachinaaudio.player.ui.components.GrantedTreeDialog(
            onGranted = { uri, displayName, authority ->
                grantDialogVisible = false
                onLibraryRootGranted(uri, displayName, authority)
            },
            onDismiss = { grantDialogVisible = false },
        )
    }
    // ---- Selection state (ephemeral, local, survives config change) ----
    // ArrayList<Long> is Serializable — survives Bundle save/restore on rotation.
    // Compose's rememberSaveable serializes via Bundle; Set<Long> is not safe, ArrayList is.
    var selectedIdsRaw by rememberSaveable { mutableStateOf(arrayListOf<Long>()) }
    // Derived Set for O(1) contains checks. Rebuild on raw change.
    val selectedIds = remember(selectedIdsRaw) { selectedIdsRaw.toSet() }
    // Mutator — updates the raw list, which triggers recomposition
    fun setSelectedIds(newSet: Set<Long>) { selectedIdsRaw = ArrayList(newSet) }
    val inSelectionMode = selectedIds.isNotEmpty()

    // Folder browser back — composed FIRST so the selection-mode BackHandler below takes
    // priority. In Compose, the LAST-composed enabled BackHandler wins. When both are active
    // (folder stack non-empty AND in selection mode) selection mode is the stronger intent.
    BackHandler(enabled = viewMode == LibraryViewMode.FOLDERS && folderNavStack.isNotEmpty()) {
        onNavigateFolderUp()
    }

    BackHandler(enabled = inSelectionMode) {
        setSelectedIds(emptySet())
    }

    // Sub-tab state — persisted via rememberSaveable (survives config change + process death).
    // Default: Local tab.
    var subTab by rememberSaveable { mutableStateOf(LibrarySubTab.Local) }

    val listState = rememberLazyListState()

    // The Folders list's scroll state and the last-seen folder path, in ONE
    // saveable scope (here, outside the `subTab` and `viewMode` branches) so they are saved and restored
    // together. They live here, not in FolderBrowserContent, because the view toggle and the Local ↔ Streaming
    // sub-tab both take FolderBrowserContent out of composition, and state remembered inside it is lost there.
    // The slot is written BEFORE the reset's scrollToItem(0), so a reset that does not finish is not retried on
    // re-entry. Two things can end that call early: another scroll taking the same MutatorMutex on the list state,
    // which is only ever the listener's own (the scrollbar drag, or a touch on the list), so the position kept is
    // one the listener chose; or the effect's coroutine being cancelled, by a newer folder (whose run resets
    // again) or by Folders leaving the screen within the frame. Restoring a parent folder's position on Back is
    // out of scope.
    val folderListState = rememberLazyListState()
    val lastSeenFolderPath = rememberSaveable { mutableStateOf<String?>(null) }

    // Suspend per-row title marquees while the Tracks list is in motion; restore them a short
    // settle window AFTER it stops. The post-settle debounce is load-bearing — re-arming marquee
    // on the settle frame collides with the stretch-overscroll recede and freezes it (see
    // rememberDebouncedMarqueeActive). See SongItem's marqueeActive KDoc for the fling-jank
    // rationale for suspending during motion.
    val tracksMarqueeActive = rememberDebouncedMarqueeActive(listState)

    val effectiveSortMode = sortMode

    // Pre-built off-thread — zero computation on the UI thread.
    // tracksUiModel is produced by PlaybackViewModel.tracksUiModel on Dispatchers.Default.
    // sortedSongs matches the display order; items includes section headers; letterIndex
    // maps first-char to lazy-list position for the fast-scroll sidebar.
    val libraryItems = tracksUiModel.items
    val letterIndexMap = tracksUiModel.letterIndex
    val sortedSongsForScope = tracksUiModel.sortedSongs

    Column(modifier = modifier.fillMaxSize()) {
        // Page title (registry.H1): VoxScreenHeader.
        VoxScreenHeader(title = "LIBRARY")

        // Local / Streaming sub-tab selector.
        // Bottom bar remains 5 tabs; Streaming is a sub-tab within Library, not a
        // top-level destination.
        //
        // registry.L2 mode-selector tab strip zone: fixed small peer-option set
        // (2 entries) → Row + weight(1f) equal-width FilterChips, matching the
        // ViewModeSelector idiom below in this file (the canonical instance of the
        // zone). A Material3 PrimaryTabRow is not used: it would be an
        // un-registered second tab idiom on the same screen as
        // the canonical strip.
        val subTabDims = LocalVoxDimensions.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = subTabDims.spacerSm)
                .padding(horizontal = subTabDims.horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(subTabDims.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LibrarySubTab.entries.forEach { tab ->
                FilterChip(
                    modifier = Modifier.weight(1f),
                    selected = subTab == tab,
                    enabled = true,
                    onClick = { subTab = tab },
                    colors = FilterChipDefaults.filterChipColors(),
                    border = FilterChipDefaults.filterChipBorder(enabled = true, selected = subTab == tab),
                    label = {
                        Text(
                            text = tab.name,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }

        // Streaming sub-tab — always rendered when selected (I38: no hidden-on-empty).
        if (subTab == LibrarySubTab.Streaming) {
            // Hold a discovery session for the span the Streaming sub-tab is
            // selected AND the app is started. A UI lease must not outlive the
            // app being visible: a held discovery lease keeps the service
            // declaring `dataSync`, which the platform bounds. So the lease is
            // acquired at each start and released at each stop and on leaving
            // composition (leaving the sub-tab or this screen).
            // Keyed on browseSession (a theoretical module swap re-pairs
            // acquire/release).
            // The Streaming sub-tab is itself the
            // DLNA DISCOVERY SURFACE — SSDP is how DLNA rows come to exist here,
            // and the Scan button (onRescan) routes to browseSession.wake() when the
            // discovery loop is not running, or discoveryManager.rescan() when
            // it is) either restarts a dead discovery attempt or sends an
            // M-SEARCH on the ALREADY-OPEN socket, a no-op unless the discovery
            // tier is live. So this consumer genuinely needs discovery whenever
            // the sub-tab is shown, INDEPENDENT of the current row set: a
            // row-set-derived predicate would under-hold at cold start (empty
            // list ⇒ SSDP never starts ⇒ DLNA never discovered) and neuter the
            // Scan button, breaking DLNA byte-identical behavior. The
            // per-server native/DLNA distinction removes the multicast
            // lock for lives at the SINGLE-server browse route and the playback
            // guard, where the lane is actually known; the multi-lane discovery
            // list stays discovery=true. Explicit `true` (not the bare default)
            // documents that this is a deliberate always-discover surface.
            androidx.lifecycle.compose.LifecycleStartEffect(browseSession) {
                browseSession?.acquire(needsDiscovery = true)
                onStopOrDispose { browseSession?.release(needsDiscovery = true) }
            }
            StreamingLibraryContent(
                networkSources = networkSources,
                scanStatus = scanStatus,
                onScanTap = onRescan,
                onSourceTap = onNetworkSourceTap,
            )
            return
        }

        // View mode selector (Tracks / Artists / Albums) — Local sub-tab only.
        ViewModeSelector(viewMode = viewMode, onViewModeChanged = onViewModeChanged)

        // Search bar — Artists and Albums tabs only. Tracks embeds search in its header.
        // Folders tab excluded: folder browser derives from unfiltered folderTree so the
        // query would be silently ignored.
        if (onSearchQueryChanged != null &&
            viewMode != LibraryViewMode.TRACKS &&
            viewMode != LibraryViewMode.FOLDERS
        ) {
            // Enumerate all values
            // explicitly (no `else`) so the compiler enforces exhaustiveness — a new
            // LibraryViewMode value that reaches this `when` without an explicit branch
            // is a build error, not a silently-wrong placeholder string. TRACKS and
            // FOLDERS are unreachable here (excluded by the guard above) but required
            // for exhaustiveness; their strings are placeholders.
            val searchPlaceholder = when (viewMode) {
                LibraryViewMode.ARTISTS -> "Search for artist name"
                LibraryViewMode.ALBUM_ARTISTS -> "Search for album artist name"
                LibraryViewMode.ALBUMS -> "Search for album name"
                LibraryViewMode.TRACKS -> "Search for track name"
                LibraryViewMode.FOLDERS -> "Search for track name"
            }
            SearchBar(query = searchQuery, onQueryChanged = onSearchQueryChanged,
                placeholder = searchPlaceholder)
        }

        // View-mode content switch
        when (viewMode) {
            LibraryViewMode.ARTISTS -> {
                LibraryDivider()
                ArtistListContent(
                    artists = if (searchQuery.isBlank()) artists
                        else artists.filter { it.name.lowercase().contains(searchQuery.lowercase()) },
                    allSongs = libraryFeedSongs,
                    onArtistTap = onArtistTap,
                    onPlaySelected = onPlaySelected,
                    onPlayNext = onPlayNext,
                    onAppendToQueue = onAppendToQueue,
                    onAddToPlaylist = onAddToPlaylist,
                    stripArticle = stripArticleOnArtistSort,
                    isAlbumArtistFacet = false,
                )
                return
            }
            LibraryViewMode.ALBUM_ARTISTS -> {
                // Same content composable,
                // album-artist roster + facet-aware tap (routes ?facet=albumArtist) +
                // facet-aware context-menu scope.
                LibraryDivider()
                ArtistListContent(
                    artists = if (searchQuery.isBlank()) albumArtists
                        else albumArtists.filter { it.name.lowercase().contains(searchQuery.lowercase()) },
                    allSongs = libraryFeedSongs,
                    onArtistTap = onAlbumArtistTap,
                    onPlaySelected = onPlaySelected,
                    onPlayNext = onPlayNext,
                    onAppendToQueue = onAppendToQueue,
                    onAddToPlaylist = onAddToPlaylist,
                    stripArticle = stripArticleOnArtistSort,
                    isAlbumArtistFacet = true,
                )
                return
            }
            LibraryViewMode.ALBUMS -> {
                LibraryDivider()
                AlbumListContent(
                    albums = if (searchQuery.isBlank()) albums
                        else albums.filter {
                            it.albumName.lowercase().contains(searchQuery.lowercase()) ||
                                it.artistName.lowercase().contains(searchQuery.lowercase())
                        },
                    allSongs = libraryFeedSongs,
                    onAlbumTap = onAlbumTap,
                    onPlaySelected = onPlaySelected,
                    onPlayNext = onPlayNext,
                    onAppendToQueue = onAppendToQueue,
                    onAddToPlaylist = onAddToPlaylist,
                )
                return
            }
            LibraryViewMode.FOLDERS -> {
                FolderBrowserContent(
                    folderTree = folderTree,
                    currentFolderNode = currentFolderNode,
                    folderNavStack = folderNavStack,
                    sortMode = folderSortMode,
                    onSortModeChanged = onFolderSortModeChanged,
                    currentPlayingUri = currentPlayingUri,
                    onNavigateIntoFolder = onNavigateIntoFolder,
                    onNavigateFolderUp = onNavigateFolderUp,
                    onNavigateFolderToRoot = onNavigateFolderToRoot,
                    onNavigateFolderTo = onNavigateFolderTo,
                    onPlayFolder = onPlayFolder,
                    onShuffleFolder = onShuffleFolder,
                    onSongTap = onSongTap,
                    selectedIds = selectedIds,
                    setSelectedIds = ::setSelectedIds,
                    inSelectionMode = inSelectionMode,
                    onPlaySelected = onPlaySelected,
                    onPlayNext = onPlayNext,
                    onAppendToQueue = onAppendToQueue,
                    onAddToPlaylist = onAddToPlaylist,
                    folderListState = folderListState,
                    lastSeenFolderPath = lastSeenFolderPath,
                )
                return
            }
            LibraryViewMode.TRACKS -> { /* fall through to existing track view */ }
        }

        // Header (normal or selection mode)
        if (inSelectionMode) {
            SelectionHeader(
                selectedCount = selectedIds.size,
                totalCount = songs.size,
                onSelectAll = { setSelectedIds(songs.map { it.id }.toSet()) },
                onDeselectAll = { setSelectedIds(emptySet()) },
                onPlaySelected = {
                    val selected = songs.filter { it.id in selectedIds }
                    onPlaySelected?.invoke(selected)
                    setSelectedIds(emptySet())
                },
                onPlayNext = {
                    val selected = songs.filter { it.id in selectedIds }
                    onPlayNext?.invoke(selected)
                    setSelectedIds(emptySet())
                },
                onAppendToQueue = {
                    val selected = songs.filter { it.id in selectedIds }
                    onAppendToQueue?.invoke(selected)
                    setSelectedIds(emptySet())
                },
                onAddToPlaylist = if (onAddToPlaylist != null) {
                    {
                        val selected = songs.filter { it.id in selectedIds }
                        onAddToPlaylist.invoke(selected)
                        setSelectedIds(emptySet())
                    }
                } else null,
            )
        } else {
            LibraryHeader(
                trackCount = songs.size,
                sortMode = sortMode,
                onSortModeChanged = onSortModeChanged,
                onPlayAll = onPlayAll,
                onShuffleAll = onShuffleAll,
                searchQuery = searchQuery,
                onSearchQueryChanged = onSearchQueryChanged ?: {},
                logicalViewEnabled = logicalViewEnabled,
                onLogicalViewToggle = onLogicalViewToggle,
                showLogicalViewToggle = showLogicalViewToggle,
                filterState = filterState,
                onFilterPillTap = onFilterPillTap,
            )
        }

        LibraryDivider()

        // Sidebar only meaningful for alphabetically ordered sorts. Set
        // extracted as file-scope [sidebarApplicableTrackSortModes] so the
        // chrome-exhaustiveness invariant is testable.
        val sidebarApplicable = effectiveSortMode in sidebarApplicableTrackSortModes

        // Draggable scrollbar surface
        // for the RECENT-sorted Tracks tab. Mutually exclusive with
        // sidebarApplicable above by enumeration — RECENT is not in the
        // alphabetical set. scrollbarGrabState is hoisted here so the
        // .lazyVerticalScrollbar modifier on the LazyColumn (thumb-alpha
        // switch) and the LazyVerticalScrollbarOverlay sibling (pointer-
        // input chain + try/finally reset) share the same MutableState.
        val isRecentMode = effectiveSortMode in scrollbarApplicableTrackSortModes
        val scrollbarGrabState = remember { mutableStateOf(false) }
        // Hoist
        // the conditional scrollbar modifier into a remember slot keyed on
        // isRecentMode. Tracks tab recomposes on every search-bar keystroke
        // (searchQuery drives filtered songs/libraryItems); without the
        // remember, the inline `.then(if (isRecentMode) Modifier.lazyVerticalScrollbar(...) else Modifier)`
        // reallocates a fresh draw modifier on every keystroke, forcing the
        // draw node to detach+reattach each frame. The remember slot
        // stabilizes the modifier identity across recomposes that don't
        // flip isRecentMode.
        val scrollbarModifier = remember(isRecentMode, listState, scrollbarGrabState) {
            if (isRecentMode) Modifier.lazyVerticalScrollbar(
                state = listState,
                grabState = scrollbarGrabState,
            ) else Modifier
        }

        when {
            songs.isEmpty() && searchQuery.isNotEmpty() -> NoSearchResultsState(query = searchQuery)
            // Filter-induced empty — must precede the generic empty catch-all so that a filtered-empty
            // library shows the escape CTA rather than the "grant permission / scan" prompt.
            // Predicate: filter is non-empty AND songs list is empty (the filter narrowed everything
            // out). On a fresh install before scan completes, both `songs` and `filterState` start
            // empty — `!filterState.isEmpty()` is false, so the next branch (`EmptyLibraryState`)
            // correctly handles the no-permission / scan-in-progress state. No additional guard
            // needed: filter cannot be active until the user has visited Tracks tab and tapped
            // Apply, which requires data to interact with.
            songs.isEmpty() && !filterState.isEmpty() -> FilterEmptyState(onClearAll = onClearAllFilters)
            !hasMediaPermission || songs.isEmpty() -> {
                // Three-state empty branch:
                //   Idle-Empty    → existing EmptyLibraryState
                //   Scanning      → CogitatingSigil (cog + cycling-dots)
                //   Idle-Populated → bypasses this branch entirely
                val showScanning = shouldShowScanning(hasMediaPermission, isScanning)
                Crossfade(
                    targetState = showScanning,
                    animationSpec = tween(durationMillis = 300),
                    label = "cogitating-sigil-crossfade",
                ) { scanning ->
                    if (scanning) {
                        com.voxmachinaaudio.player.ui.components.CogitatingSigil(
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        EmptyLibraryState(
                            hasMediaPermission = hasMediaPermission,
                            libraryScanCompleted = libraryScanCompleted,
                            onGrantAndRescan = onGrantAndRescan,
                        )
                    }
                }
            }
            else -> {
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(
                            // sidebar branch: 24.dp inherited.
                            // isRecentMode branch: 14.dp = barWidth(4) +
                            // rightInset(4) + clearance(6) — universal sub-bucket
                            // sentinel per Gripped Rail rev1.5 doctrine. 6.dp
                            // clearance is explicitly NOT bucketed via
                            // voxDims.spacerXs because the thing being cleared
                            // (a 4dp universal ornament) is itself not bucketed.
                            end = when {
                                sidebarApplicable -> 24.dp
                                isRecentMode -> 14.dp
                                else -> 0.dp
                            },
                        ),
                        modifier = Modifier
                            .fillMaxSize()
                            .then(scrollbarModifier),
                    ) {
                        items(
                            items = libraryItems,
                            key = { item ->
                                when (item) {
                                    is LibraryItem.Header -> "header_${item.text}"
                                    is LibraryItem.Track -> item.song.id
                                }
                            },
                        ) { item ->
                            when (item) {
                                is LibraryItem.Header -> {
                                    val sectionAllSelected = inSelectionMode &&
                                        item.songIds.isNotEmpty() &&
                                        item.songIds.all { it in selectedIds }
                                    SectionHeaderRow(
                                        text = item.text,
                                        inSelectionMode = inSelectionMode,
                                        allSelected = sectionAllSelected,
                                        onClick = if (inSelectionMode) {
                                            {
                                                // Toggle: if all selected → deselect section, else select section
                                                if (sectionAllSelected) {
                                                    setSelectedIds(selectedIds - item.songIds.toSet())
                                                } else {
                                                    setSelectedIds(selectedIds + item.songIds.toSet())
                                                }
                                            }
                                        } else null,
                                        onLongClick = if (!inSelectionMode && item.songIds.isNotEmpty()) {
                                            { setSelectedIds(item.songIds.toSet()) }
                                        } else null,
                                    )
                                }
                                is LibraryItem.Track -> {
                                    val song = item.song
                                    SongItem(
                                        song = song,
                                        isPlaying = song.uri == currentPlayingUri,
                                        isSelected = song.id in selectedIds,
                                        marqueeActive = tracksMarqueeActive,
                                        formatTag = if (song.isDsd) "DSD" else null,
                                        onClick = {
                                            if (inSelectionMode) {
                                                setSelectedIds(if (song.id in selectedIds) {
                                                    selectedIds - song.id
                                                } else {
                                                    selectedIds + song.id
                                                })
                                            } else {
                                                val scope = extractGroupScope(song, sortedSongsForScope, effectiveSortMode)
                                                onSongTap(song, scope)
                                            }
                                        },
                                        onLongClick = {
                                            setSelectedIds(if (song.id in selectedIds) {
                                                selectedIds - song.id
                                            } else {
                                                selectedIds + song.id
                                            })
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Fast scroll sidebar (A-Z) — hidden for non-alphabetical sorts (Law P4)
                    if (sidebarApplicable && letterIndexMap.isNotEmpty() && songs.size > 50 && searchQuery.isEmpty()) {
                        FastScrollSidebar(
                            letterIndexMap = letterIndexMap,
                            listState = listState,
                            modifier = Modifier.align(Alignment.CenterEnd),
                        )
                    }

                    // Draggable scrollbar
                    // overlay for RECENT-sorted Tracks tab. Sort-mode mutex with
                    // FastScrollSidebar above by enumeration — sidebarApplicable
                    // excludes RECENT. The overlay's auto-hide (visibleItems.size
                    // >= totalCount inside lazyVerticalScrollbar) handles short
                    // libraries; no songs.size threshold here, unlike the sidebar.
                    // try/finally grab-state reset lives inside
                    // LazyVerticalScrollbarOverlay; call site only passes state.
                    if (isRecentMode) {
                        LazyVerticalScrollbarOverlay(
                            state = listState,
                            isGrabbing = scrollbarGrabState,
                        )
                    }
                }
            }
        }

        // ── Filter dialog (modal; rendered when dialogDraft is non-null) ─────────────────────
        // dialogDraft is a stable snapshot captured at dialog-open via viewModel.openFilterDialog().
        // It does NOT change during the dialog's open lifetime: background filterState mutations
        // (e.g., unrelated recompositions) do not alter the snapshot held in _dialogDraftState.
        // SectionedSieveDialog's remember(draft) re-key is therefore safe — Known Risk #6 closure.
        dialogDraft?.let { stableDraft ->
            // Capture VoxDimensions in the @Composable scope so the body lambda
            // (LazyListScope, not @Composable) can reference structural tokens.
            val dialogVoxDims = LocalVoxDimensions.current
            SectionedSieveDialog(
                title = "Filters" +
                    activeFilterCount(filterState).let { if (it > 0) " · $it" else "" },
                draft = stableDraft,
                onApply = onFilterDialogApply,
                onDismiss = onFilterDialogDismiss,
                body = { currentDraft, onDraftChange ->
                    val counts = facetCounts
                    // Format section
                    val formatOptions = counts?.formats?.keys?.sorted() ?: emptyList()
                    if (formatOptions.isNotEmpty()) {
                        item { SieveDialogSectionHeader(text = "Format", voxDims = dialogVoxDims) }
                        items(formatOptions.size) { index ->
                            val formatKey = formatOptions[index]
                            val count = counts?.formats?.get(formatKey)
                            VoxCheckboxRow(
                                label = formatLabel(formatKey),
                                count = count?.let { formatCount(it) },
                                checked = formatKey in currentDraft.formats,
                                enabled = count == null || count > 0 || formatKey in currentDraft.formats,
                                onCheckedChange = { checked ->
                                    onDraftChange(
                                        if (checked) currentDraft.copy(formats = currentDraft.formats + formatKey)
                                        else currentDraft.copy(formats = currentDraft.formats - formatKey),
                                    )
                                },
                            )
                            if (index < formatOptions.size - 1) {
                                HorizontalDivider(
                                    color = DimWhite.copy(alpha = 0.15f),
                                    modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                                )
                            }
                        }
                    }
                    // Lossy / Lossless section
                    val llOptions = counts?.lossyLossless?.keys?.sortedBy { it.ordinal }
                        ?: LossyLossless.values().toList()
                    item { SieveDialogSectionHeader(text = "Lossy / Lossless", voxDims = dialogVoxDims) }
                    items(llOptions.size) { index ->
                        val ll = llOptions[index]
                        val count = counts?.lossyLossless?.get(ll)
                        VoxCheckboxRow(
                            label = when (ll) {
                                LossyLossless.LOSSLESS -> "Lossless"
                                LossyLossless.LOSSY -> "Lossy"
                            },
                            count = count?.let { formatCount(it) },
                            checked = ll in currentDraft.lossyLossless,
                            enabled = count == null || count > 0 || ll in currentDraft.lossyLossless,
                            onCheckedChange = { checked ->
                                onDraftChange(
                                    if (checked) currentDraft.copy(lossyLossless = currentDraft.lossyLossless + ll)
                                    else currentDraft.copy(lossyLossless = currentDraft.lossyLossless - ll),
                                )
                            },
                        )
                        if (index < llOptions.size - 1) {
                            HorizontalDivider(
                                color = DimWhite.copy(alpha = 0.15f),
                                modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                            )
                        }
                    }
                    // Duration section (enum-driven: always render)
                    val durationOptions = counts?.durationBuckets?.keys?.sortedBy { it.ordinal }
                        ?: DurationBucket.values().toList()
                    item { SieveDialogSectionHeader(text = "Duration", voxDims = dialogVoxDims) }
                    items(durationOptions.size) { index ->
                        val bucket = durationOptions[index]
                        val count = counts?.durationBuckets?.get(bucket)
                        VoxCheckboxRow(
                            label = when (bucket) {
                                DurationBucket.SHORT -> "Under 2 min"
                                DurationBucket.MEDIUM -> "2–5 min"
                                DurationBucket.LONG -> "5–10 min"
                                DurationBucket.EPIC -> "Over 10 min"
                            },
                            count = count?.let { formatCount(it) },
                            checked = bucket in currentDraft.durationBuckets,
                            enabled = count == null || count > 0 || bucket in currentDraft.durationBuckets,
                            onCheckedChange = { checked ->
                                onDraftChange(
                                    if (checked) currentDraft.copy(durationBuckets = currentDraft.durationBuckets + bucket)
                                    else currentDraft.copy(durationBuckets = currentDraft.durationBuckets - bucket),
                                )
                            },
                        )
                        if (index < durationOptions.size - 1) {
                            HorizontalDivider(
                                color = DimWhite.copy(alpha = 0.15f),
                                modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                            )
                        }
                    }
                    // Bit Depth section (data-driven: only render when counts present)
                    val bitDepthOptions = counts?.bitDepths?.keys?.sorted() ?: emptyList()
                    if (bitDepthOptions.isNotEmpty()) {
                        item { SieveDialogSectionHeader(text = "Bit Depth", voxDims = dialogVoxDims) }
                        items(bitDepthOptions.size) { index ->
                            val bd = bitDepthOptions[index]
                            val count = counts?.bitDepths?.get(bd)
                            VoxCheckboxRow(
                                label = if (bd == 1) "DSD" else "$bd-bit",
                                count = count?.let { formatCount(it) },
                                checked = bd in currentDraft.bitDepths,
                                enabled = count == null || count > 0 || bd in currentDraft.bitDepths,
                                onCheckedChange = { checked ->
                                    onDraftChange(
                                        if (checked) currentDraft.copy(bitDepths = currentDraft.bitDepths + bd)
                                        else currentDraft.copy(bitDepths = currentDraft.bitDepths - bd),
                                    )
                                },
                            )
                            if (index < bitDepthOptions.size - 1) {
                                HorizontalDivider(
                                    color = DimWhite.copy(alpha = 0.15f),
                                    modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                                )
                            }
                        }
                    }
                    // Sample Rate section (data-driven: only render when counts present)
                    val sampleRateOptions = counts?.sampleRates?.keys?.sorted() ?: emptyList()
                    if (sampleRateOptions.isNotEmpty()) {
                        item { SieveDialogSectionHeader(text = "Sample Rate", voxDims = dialogVoxDims) }
                        items(sampleRateOptions.size) { index ->
                            val rate = sampleRateOptions[index]
                            val count = counts?.sampleRates?.get(rate)
                            val rateKhz = rate / 1000.0
                            val rateLabel = "${rateKhz.let { if (it == it.toInt().toDouble()) it.toInt().toString() else "%.1f".format(it) }} kHz"
                            VoxCheckboxRow(
                                label = rateLabel,
                                count = count?.let { formatCount(it) },
                                checked = rate in currentDraft.sampleRates,
                                enabled = count == null || count > 0 || rate in currentDraft.sampleRates,
                                onCheckedChange = { checked ->
                                    onDraftChange(
                                        if (checked) currentDraft.copy(sampleRates = currentDraft.sampleRates + rate)
                                        else currentDraft.copy(sampleRates = currentDraft.sampleRates - rate),
                                    )
                                },
                            )
                            if (index < sampleRateOptions.size - 1) {
                                HorizontalDivider(
                                    color = DimWhite.copy(alpha = 0.15f),
                                    modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                                )
                            }
                        }
                    }
                    // Year section (data-driven: only render when counts present)
                    val decadeOptions = counts?.decades?.keys?.sorted() ?: emptyList()
                    if (decadeOptions.isNotEmpty()) {
                        item { SieveDialogSectionHeader(text = "Year", voxDims = dialogVoxDims) }
                        items(decadeOptions.size) { index ->
                            val decade = decadeOptions[index]
                            val count = counts?.decades?.get(decade)
                            VoxCheckboxRow(
                                label = "${decade}s",
                                count = count?.let { formatCount(it) },
                                checked = decade in currentDraft.decades,
                                enabled = count == null || count > 0 || decade in currentDraft.decades,
                                onCheckedChange = { checked ->
                                    onDraftChange(
                                        if (checked) currentDraft.copy(decades = currentDraft.decades + decade)
                                        else currentDraft.copy(decades = currentDraft.decades - decade),
                                    )
                                },
                            )
                            if (index < decadeOptions.size - 1) {
                                HorizontalDivider(
                                    color = DimWhite.copy(alpha = 0.15f),
                                    modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                                )
                            }
                        }
                    }
                    // Date Added section (enum-driven: always render)
                    val dateAddedOptions = counts?.dateAddedBuckets?.keys?.sortedBy { it.ordinal }
                        ?: DateAddedBucket.values().toList()
                    item { SieveDialogSectionHeader(text = "Date Added", voxDims = dialogVoxDims) }
                    items(dateAddedOptions.size) { index ->
                        val bucket = dateAddedOptions[index]
                        val count = counts?.dateAddedBuckets?.get(bucket)
                        VoxCheckboxRow(
                            label = when (bucket) {
                                DateAddedBucket.LAST_7_DAYS -> "Last 7 days"
                                DateAddedBucket.LAST_30_DAYS -> "Last 30 days"
                                DateAddedBucket.LAST_YEAR -> "Last year"
                                DateAddedBucket.OLDER -> "Older"
                            },
                            count = count?.let { formatCount(it) },
                            checked = bucket in currentDraft.dateAddedBuckets,
                            enabled = count == null || count > 0 || bucket in currentDraft.dateAddedBuckets,
                            onCheckedChange = { checked ->
                                onDraftChange(
                                    if (checked) currentDraft.copy(dateAddedBuckets = currentDraft.dateAddedBuckets + bucket)
                                    else currentDraft.copy(dateAddedBuckets = currentDraft.dateAddedBuckets - bucket),
                                )
                            },
                        )
                        if (index < dateAddedOptions.size - 1) {
                            HorizontalDivider(
                                color = DimWhite.copy(alpha = 0.15f),
                                modifier = Modifier.padding(horizontal = dialogVoxDims.horizontalPadding),
                            )
                        }
                    }
                },
            )
        }
    }
}

// ---- Library item sealed class for section headers ----

sealed interface LibraryItem {
    data class Header(val text: String, val songIds: List<Long> = emptyList()) : LibraryItem
    data class Track(val song: Song) : LibraryItem
}

/**
 * Pre-built Tracks tab UI model produced off-thread by [PlaybackViewModel.tracksUiModel].
 *
 * All three fields are immutable snapshots — safe to read from any Composable without
 * recomputation. [EMPTY] is the stable initial value before the first emission.
 */
data class TracksUiModel(
    val items: List<LibraryItem> = emptyList(),
    val letterIndex: Map<Char, Int> = emptyMap(),
    val sortedSongs: List<Song> = emptyList(),
) {
    companion object {
        val EMPTY = TracksUiModel()
    }
}

internal fun buildLibraryItems(songs: List<Song>, sortMode: SortMode): List<LibraryItem> {
    if (songs.isEmpty()) return emptyList()

    val sorted = if (sortMode == SortMode.FOLDER) {
        val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
        songs.sortedWith(compareBy<Song, String>(collator) { it.folderPath }.thenBy(collator) { it.title })
    } else {
        songs
    }

    val groupKey: ((Song) -> String)? = when (sortMode) {
        SortMode.ARTIST -> { song -> if (song.artist == "<unknown>") "Unknown" else song.artist }
        SortMode.ALBUM -> { song -> if (song.album == "<unknown>") "Unknown" else song.album }
        SortMode.ALBUM_ARTIST -> { song ->
            val key = song.effectiveAlbumArtist()
            if (key == "<unknown>") "Unknown" else key
        }
        SortMode.FOLDER -> { song -> song.folderPath.ifEmpty { "/" } }
        else -> null
    }

    if (groupKey == null) {
        return sorted.map { LibraryItem.Track(it) }
    }

    // Use Collator-consistent comparison for group boundaries.
    // The sort uses Collator.SECONDARY (case/accent insensitive), so the grouping
    // must use the same equivalence — otherwise the same logical group can appear
    // non-contiguously, producing duplicate header keys. charter.§I.1: truth.
    val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
        strength = java.text.Collator.SECONDARY
    }

    // Two-pass: first group songs, then build items with header songIds.
    val groups = mutableListOf<Pair<String, MutableList<Song>>>()
    var lastGroup: String? = null
    for (song in sorted) {
        val group = groupKey(song)
        val isSameGroup = lastGroup != null && collator.compare(group, lastGroup) == 0
        if (!isSameGroup) {
            groups.add(group to mutableListOf(song))
            lastGroup = group
        } else {
            groups.last().second.add(song)
        }
    }

    val items = mutableListOf<LibraryItem>()
    for ((group, groupSongs) in groups) {
        items.add(LibraryItem.Header(group, groupSongs.map { it.id }))
        groupSongs.mapTo(items) { LibraryItem.Track(it) }
    }
    return items
}

internal fun buildLetterIndexMap(
    items: List<LibraryItem>,
    sortMode: SortMode,
    stripArticleOnArtistSort: Boolean = false,   // NEW — default OFF preserves all existing callers
): Map<Char, Int> {
    // No alphabetical index for recent sort — the sidebar hides via isEmpty() check.
    if (sortMode == SortMode.RECENT) return emptyMap()

    val map = mutableMapOf<Char, Int>()
    for ((index, item) in items.withIndex()) {
        val text = when (item) {
            // Header branch: ARTIST mode wraps with articleAwareSortKey; all other modes raw.
            is LibraryItem.Header -> when (sortMode) {
                SortMode.ARTIST -> articleAwareSortKey(item.text, stripArticleOnArtistSort)
                else            -> item.text
            }
            is LibraryItem.Track -> when (sortMode) {
                SortMode.TITLE -> item.song.title
                SortMode.ARTIST -> articleAwareSortKey(item.song.artist, stripArticleOnArtistSort)   // wrap — ARTIST branch only
                SortMode.ALBUM -> item.song.album
                SortMode.ALBUM_ARTIST -> item.song.effectiveAlbumArtist()
                SortMode.FOLDER -> item.song.folderPath.substringAfterLast('/')
                SortMode.RECENT -> null // unreachable — early return above
                SortMode.FILENAME -> item.song.fileName
                SortMode.TRACK_NUMBER -> null // no alpha index for an ordinal sort — mirrors RECENT
            }
        }
        val ch = text?.firstOrNull()?.uppercaseChar() ?: continue
        val firstChar = if (ch.isLetter()) ch else '#'   // PRESERVE non-letter bucket guard ("4 Non Blondes"/"$uicideboy$"/"!!!" → '#')
        if (firstChar !in map) {
            map[firstChar] = index
        }
    }
    return map
}

internal fun computeFolderLetterBucket(name: String): Char {
    if (name.isEmpty()) return '#'
    val nfd = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
    val base = nfd.firstOrNull { !it.isWhitespace() && it.category != CharCategory.NON_SPACING_MARK }
        ?: return '#'  // whitespace-only or combining-mark-only — bucket as '#'
    val upper = base.uppercaseChar()
    return if (upper in 'A'..'Z') upper else '#'
}

internal fun buildFolderLetterIndex(folders: List<FolderNode>): Map<Char, Int> {
    val map = mutableMapOf<Char, Int>()
    folders.forEachIndexed { index, folder ->
        // FolderNode.name is non-empty in practice (FolderTreeBuilder.buildNode applies
        // an `ifEmpty { path }` fallback). The empty-name branch in computeFolderLetterBucket
        // is defense-in-depth for callers constructing FolderNode outside the builder.
        map.putIfAbsent(computeFolderLetterBucket(folder.name), index)
    }
    return map
}

/**
 * Extract the context-scoped song list for queue building.
 *
 * When sorted by Artist/Album/AlbumArtist/Folder (grouped view), returns only songs
 * in the same group as the tapped song — closed scope.
 * When sorted by Title/Date Added (flat view), returns the entire list.
 */
private fun extractGroupScope(song: Song, songs: List<Song>, sortMode: SortMode): List<Song> {
    val groupKey: ((Song) -> String)? = when (sortMode) {
        SortMode.ARTIST -> { s -> s.artist }
        SortMode.ALBUM -> { s -> s.album }
        SortMode.ALBUM_ARTIST -> { s -> s.effectiveAlbumArtist() }
        SortMode.FOLDER -> { s -> s.folderPath }
        else -> null
    }
    if (groupKey == null) return songs
    // Use Collator.SECONDARY for group matching — consistent with buildLibraryItems
    // group-boundary detection. Prevents scope/display divergence on case/accent variants.
    val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
        strength = java.text.Collator.SECONDARY
    }
    val targetGroup = groupKey(song)
    return songs.filter { collator.compare(groupKey(it), targetGroup) == 0 }
}

// ---- Header / list divider — matches bottom nav border ----

@Composable
private fun LibraryDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(Brush.horizontalGradient(listOf(
                WarmWhiteAccent.copy(alpha = 0f),
                WarmWhiteAccent.copy(alpha = 0.15f),
                WarmWhiteAccent.copy(alpha = 0f),
            )))
    )
}

// ---- Filter helpers ----

/**
 * Count of active filter facets in a [FilterState]. Each facet with at least one selection
 * contributes 1 to the count. Used for the "Filters · N" pill label.
 */
private fun activeFilterCount(state: FilterState): Int {
    var count = 0
    if (state.formats.isNotEmpty()) count++
    if (state.lossyLossless.isNotEmpty()) count++
    if (state.bitDepths.isNotEmpty()) count++
    if (state.sampleRates.isNotEmpty()) count++
    if (state.durationBuckets.isNotEmpty()) count++
    if (state.decades.isNotEmpty()) count++
    if (state.dateAddedBuckets.isNotEmpty()) count++
    return count
}

/** Format a raw count integer as a comma-separated display string (e.g., 12847 → "12,847"). */
private fun formatCount(count: Int): String =
    java.text.NumberFormat.getIntegerInstance().format(count)

/**
 * Centered section header for the Discerning Sieve filter dialog.
 *
 * Replaces the eight inline `Text` header items in the dialog body lambda.
 * `textAlign = TextAlign.Center` + `fillMaxWidth()` ensures the label renders centered
 * regardless of its intrinsic text width. Padding matches the original inline form.
 */
@Composable
private fun SieveDialogSectionHeader(text: String, voxDims: VoxDimensions) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = DimWhite,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = voxDims.horizontalPadding,
                vertical = voxDims.spacerSm,
            ),
    )
}

/**
 * Empty-state shown when an active filter narrows the Tracks tab to zero rows.
 *
 * The filter pill remains visible above this state
 * (rendered by [LibraryHeader], not inside this composable). This composable fills
 * the remaining space below the control row — it does NOT overlay the header.
 *
 * CTA wording is "Clear all" (consistent with the dialog action row).
 *
 * `registry.E2` — non-Library empty-states are not governed by §E1; each surface picks
 * its own treatment. This surface uses `bodyLarge` / `DimWhite` / centered, no lux underline,
 * no aphorism.
 */
@Composable
private fun FilterEmptyState(
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(voxDims.spacerMd),
        ) {
            Text(
                text = "Nothing in the Archives answers these filters.",
                style = MaterialTheme.typography.bodyLarge,
                color = DimWhite,
            )
            TextButton(onClick = onClearAll) {
                Text(
                    text = "Clear all",
                    color = WarmWhiteAccent,
                )
            }
        }
    }
}

// ---- Headers ----

/**
 * Library tab header — search bar + sort menu + filter pill (Tracks tab only).
 *
 * Layout switch per `registry.L4`: on Compact
 * (`voxDims.screenClass == VoxScreenClass.Compact`), Row 1 is search-only and
 * Row 1.5 stacks Filter + Sort below; on Regular/Large all three siblings sit
 * on Row 1. Bucket detection uses `voxDims.screenClass == VoxScreenClass.Compact`
 * from [LocalVoxDimensions] — NOT `LocalConfiguration.current.screenWidthDp`
 * (which would produce wrong bucket in future two-pane contexts).
 */
@Composable
private fun LibraryHeader(
    trackCount: Int,
    sortMode: SortMode,
    onSortModeChanged: (SortMode) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    searchQuery: String = "",
    onSearchQueryChanged: (String) -> Unit = {},
    logicalViewEnabled: Boolean = false,
    onLogicalViewToggle: (Boolean) -> Unit = {},
    showLogicalViewToggle: Boolean = false,
    filterState: FilterState = FilterState(),
    onFilterPillTap: () -> Unit = {},
) {
    var showSortDropdown by remember { mutableStateOf(false) }
    val voxDims = LocalVoxDimensions.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = voxDims.horizontalPadding)
            .padding(bottom = 2.dp),
    ) {
        val isCompact = voxDims.screenClass == VoxScreenClass.Compact

        if (isCompact) {
            // Row 1 (Compact): search only — sort and filter move to Row 1.5 below.
            // Layout switch per registry.L4.
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SearchBar(
                    query = searchQuery,
                    onQueryChanged = onSearchQueryChanged,
                    placeholder = "Search",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // Row 1.5 layout switch per registry.L4:
            // natural-width siblings, total ≈158-178dp into 280dp Compact inner — overflow
            // strategy: natural-width-fits. Sibling order: Filters left, Sort right (matches
            // filter ∩ search → sort reading-order pipeline).
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
            ) {
                FilterChip(
                    selected = activeFilterCount(filterState) > 0,
                    onClick = onFilterPillTap,
                    label = {
                        Text(
                            text = if (activeFilterCount(filterState) == 0) "Filters"
                                   else "Filters · ${activeFilterCount(filterState)}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MatteBlack,
                        labelColor = WarmWhiteAccent,
                        selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.15f),
                        selectedLabelColor = WarmWhiteAccent,
                        iconColor = WarmWhiteAccent.copy(alpha = 0.7f),
                        selectedLeadingIconColor = WarmWhiteAccent,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = activeFilterCount(filterState) > 0,
                        borderColor = DimWhite.copy(alpha = 0.4f),
                        selectedBorderColor = WarmWhiteAccent.copy(alpha = 0.6f),
                    ),
                )
                Spacer(modifier = Modifier.weight(1f))
                Box {
                    FilterChip(
                        selected = false,
                        onClick = { showSortDropdown = true },
                        label = {
                            Text(
                                text = trackSortLabel(sortMode),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Filled.ArrowDropDown,
                                contentDescription = "Sort options",
                                modifier = Modifier.size(voxDims.glyphSm),
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = MatteBlack,
                            labelColor = WarmWhiteAccent,
                            iconColor = WarmWhiteAccent.copy(alpha = 0.7f),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = false,
                            borderColor = DimWhite.copy(alpha = 0.4f),
                        ),
                    )
                    androidx.compose.material3.DropdownMenu(
                        expanded = showSortDropdown,
                        onDismissRequest = { showSortDropdown = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorderSmall(),
                    ) {
                        trackSortModes.forEach { mode ->
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        text = trackSortLabel(mode),
                                        color = if (mode == sortMode) WarmWhiteAccent else SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (mode == sortMode) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    onSortModeChanged(mode)
                                    showSortDropdown = false
                                },
                            )
                        }
                        // Toggle visible only
                        // when at least one logical group exists in the library;
                        // otherwise the surface is doctrinally inert (toggle has no
                        // physical/logical distinction to govern).
                        if (showLogicalViewToggle) {
                            androidx.compose.material3.HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (logicalViewEnabled) "Show Duplicates" else "Hide Duplicates",
                                        color = SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                },
                                onClick = {
                                    onLogicalViewToggle(!logicalViewEnabled)
                                    showSortDropdown = false
                                },
                            )
                        }
                    }
                }
            }
        } else {
            // Row 1 (Regular/Large): all three siblings on one row. Search weight(1f),
            // Sort natural-width, Filter natural-width. spacerSm between Sort and Filter.
            // Layout per registry.L4.
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
            ) {
                SearchBar(
                    query = searchQuery,
                    onQueryChanged = onSearchQueryChanged,
                    placeholder = "Search",
                    modifier = Modifier.weight(1f),
                )

                Box {
                    FilterChip(
                        selected = false,
                        onClick = { showSortDropdown = true },
                        label = {
                            Text(
                                text = trackSortLabel(sortMode),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Filled.ArrowDropDown,
                                contentDescription = "Sort options",
                                modifier = Modifier.size(voxDims.glyphSm),
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = MatteBlack,
                            labelColor = WarmWhiteAccent,
                            iconColor = WarmWhiteAccent.copy(alpha = 0.7f),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = false,
                            borderColor = DimWhite.copy(alpha = 0.4f),
                        ),
                    )
                    androidx.compose.material3.DropdownMenu(
                        expanded = showSortDropdown,
                        onDismissRequest = { showSortDropdown = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorderSmall(),
                    ) {
                        trackSortModes.forEach { mode ->
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        text = trackSortLabel(mode),
                                        color = if (mode == sortMode) WarmWhiteAccent else SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (mode == sortMode) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    onSortModeChanged(mode)
                                    showSortDropdown = false
                                },
                            )
                        }
                        // Toggle visible only
                        // when at least one logical group exists in the library;
                        // otherwise the surface is doctrinally inert (toggle has no
                        // physical/logical distinction to govern).
                        if (showLogicalViewToggle) {
                            androidx.compose.material3.HorizontalDivider(color = DimWhite.copy(alpha = 0.15f))
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (logicalViewEnabled) "Show Duplicates" else "Hide Duplicates",
                                        color = SoftWhite,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                },
                                onClick = {
                                    onLogicalViewToggle(!logicalViewEnabled)
                                    showSortDropdown = false
                                },
                            )
                        }
                    }
                }

                // Filter pill — rightmost sibling on Regular/Large (voxDims.spacerSm gap from Sort).
                // Explicit FilterChipDefaults color overrides — no ambient Material3 theme routing
                // per registry.C1 cross-category constraint.
                FilterChip(
                    selected = activeFilterCount(filterState) > 0,
                    onClick = onFilterPillTap,
                    label = {
                        Text(
                            text = if (activeFilterCount(filterState) == 0) "Filters"
                                   else "Filters · ${activeFilterCount(filterState)}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MatteBlack,
                        labelColor = WarmWhiteAccent,
                        selectedContainerColor = WarmWhiteAccent.copy(alpha = 0.15f),
                        selectedLabelColor = WarmWhiteAccent,
                        iconColor = WarmWhiteAccent.copy(alpha = 0.7f),
                        selectedLeadingIconColor = WarmWhiteAccent,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = activeFilterCount(filterState) > 0,
                        borderColor = DimWhite.copy(alpha = 0.4f),
                        selectedBorderColor = WarmWhiteAccent.copy(alpha = 0.6f),
                    ),
                )
            }
        }

        // Row 2: track count + transport — registry.L2 action-row strategy:
        // weight(1f) on the track-count text consumes remaining space; transport IconButtons
        // use Material default 48dp touch target (no .size() override) per registry.B2 /
        // Geometric Canon II.5. Icon visual size retained at 20.dp (sub-bucket sentinel).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = voxDims.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$trackCount ${if (trackCount == 1) "track" else "tracks"}",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.7f),
                modifier = Modifier.weight(1f),
            )
            // TM-009: .size(36.dp) removed — below 48dp touch-target floor (geometric.II.5).
            // Material IconButton default 48dp target preserved.
            IconButton(onClick = onPlayAll) {
                Icon(Icons.Filled.PlayArrow, "Play All", tint = WarmWhiteAccent,
                    modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onShuffleAll) {
                Icon(Icons.Filled.Shuffle, "Shuffle All", tint = WarmWhiteAccent,
                    modifier = Modifier.size(20.dp))
            }
        }
    }
}

internal val trackSortModes = listOf(SortMode.TITLE, SortMode.ARTIST, SortMode.ALBUM, SortMode.ALBUM_ARTIST, SortMode.RECENT)

// The
// right-edge chrome assignment for Tracks-tab sort modes lives in two
// places that must stay in sync with [trackSortModes]:
//   - [sidebarApplicableTrackSortModes] → modes that get FastScrollSidebar
//   - [scrollbarApplicableTrackSortModes] → modes that get the draggable scrollbar
// The union MUST equal trackSortModes; the two sets MUST be disjoint.
// [LibraryScreenTrackSortChromeTest] enforces both invariants; if you add
// a new SortMode to [trackSortModes], extend one of these two sets too or
// the new mode renders with no right-edge chrome at all (silent regression).
internal val sidebarApplicableTrackSortModes = setOf(
    SortMode.TITLE, SortMode.ARTIST, SortMode.ALBUM, SortMode.ALBUM_ARTIST,
)
internal val scrollbarApplicableTrackSortModes = setOf(SortMode.RECENT)
private val folderSortModes = listOf(SortMode.TITLE, SortMode.ARTIST, SortMode.ALBUM, SortMode.FILENAME, SortMode.TRACK_NUMBER)

private fun trackSortLabel(mode: SortMode) = when (mode) {
    SortMode.TITLE -> "Title"
    SortMode.ARTIST -> "Artist"
    SortMode.ALBUM -> "Album"
    SortMode.ALBUM_ARTIST -> "Album Artist"
    SortMode.RECENT -> "Recent"
    SortMode.FOLDER -> "Folder"
    SortMode.FILENAME -> "Filename"
    SortMode.TRACK_NUMBER -> "Track"
}

/**
 * Comparator for [SortMode.TRACK_NUMBER] in the folder browser: disc → track → title.
 * Disc key is the shared [normalizedDiscNumber] fold (`null`/zero/negative → disc 1, so a
 * `DISCNUMBER=0` track sorts into the disc-1 run identically to every other album surface);
 * `null` track sinks to [Int.MAX_VALUE] (untagged tracks trail, never lead). Title tie-break
 * uses the caller-supplied [collator]
 * for Collator-consistent ordering with the sibling folder-sort branches.
 *
 * Extracted as a pure function so the
 * ordering is unit-testable outside the `remember { }` block in [FolderBrowserContent] —
 * the `folderTracks` `when` has an `else` branch, so an omitted or malformed arm compiles
 * silently; this comparator is the load-bearing, test-guarded seam.
 */
internal fun folderTrackComparator(collator: java.text.Collator): Comparator<Song> =
    compareBy<Song> { normalizedDiscNumber(it.discNumber) }
        .thenBy { it.trackNumber ?: Int.MAX_VALUE }
        .thenBy(collator) { it.title }

/**
 * Whether the Folders list returns to the top: only when the listener has opened a different folder.
 *
 * [savedPath] is the path of the folder the list was last seen in (`null` for the root, and for a slot never
 * yet written); [currentPath] is the path of the folder now shown (`null` at the root).
 *
 * Re-entry by each of these routes finds them equal, so the position the hoisted list state holds stands on
 * the first frame: a tab switch, closing Now Playing, rotation (the saved state restored), the Folders →
 * Albums/Artists/Tracks → Folders view toggle, and the Local ↔ Streaming sub-tab switch (the last two leave
 * [FolderBrowserContent] but not LibraryScreen, where the state lives). A rescan within the same folder finds
 * them equal too. After process death the slot holds the saved leaf while the folder itself is not restored,
 * so the root's `null` differs and the list returns to the top.
 *
 * Extracted as a pure function so the decision is unit-testable outside
 * the composition; [FolderScrollResetEffect] applies it.
 */
internal fun shouldResetFolderScroll(savedPath: String?, currentPath: String?): Boolean =
    savedPath != currentPath

/**
 * Applies [shouldResetFolderScroll] to the Folders list: when the folder now
 * shown ([currentFolderPath]) differs from the one in [lastSeenFolderPath], records it and scrolls
 * [folderListState] to the top. The slot is written BEFORE the scroll, so a reset the listener pre-empts with a
 * scroll of their own is not retried on re-entry: the listener's position stands (the hoisted block in
 * LibraryScreen gives the full account).
 *
 * Called by [FolderBrowserContent] on every entry, with the state LibraryScreen holds. Kept as its own composable
 * so the instrumented test drives this exact effect rather than a copy.
 */
@Composable
internal fun FolderScrollResetEffect(
    folderListState: LazyListState,
    lastSeenFolderPath: MutableState<String?>,
    currentFolderPath: String?,
) {
    LaunchedEffect(currentFolderPath) {
        if (shouldResetFolderScroll(lastSeenFolderPath.value, currentFolderPath)) {
            lastSeenFolderPath.value = currentFolderPath
            folderListState.scrollToItem(0)
        }
    }
}

// ---- Folder Browser ----

/**
 * Single folder entry row in the folder browser list.
 *
 * Folder icon, name, subfolder/track count subtitle, trailing chevron.
 * Tapping navigates into the folder.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun FolderRow(
    folder: FolderNode,
    isSelected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val voxDims = LocalVoxDimensions.current
    val bgColor = if (isSelected) WarmWhiteAccent.copy(alpha = 0.12f) else null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (bgColor != null) Modifier.background(bgColor) else Modifier)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = voxDims.horizontalPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Folder,
            contentDescription = null,
            tint = WarmWhiteAccent,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = folder.name,
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite,
            )
            val subtitle = when {
                folder.subfolders.isEmpty() && folder.tracks.isEmpty() -> "Empty"
                else -> buildString {
                    if (folder.subfolders.isNotEmpty()) {
                        append("${folder.subfolders.size} subfolder${if (folder.subfolders.size == 1) "" else "s"}")
                    }
                    if (folder.subfolders.isNotEmpty() && folder.tracks.isNotEmpty()) {
                        append(" · ")
                    }
                    if (folder.tracks.isNotEmpty()) {
                        append("${folder.tracks.size} track${if (folder.tracks.size == 1) "" else "s"}")
                    }
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = DimWhite,
            )
        }
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = DimWhite,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** Collect all tracks recursively from a list of [FolderNode]s (depth-first). */
private fun collectTracksRecursive(nodes: List<FolderNode>): List<Song> =
    nodes.flatMap { node -> node.tracks + collectTracksRecursive(node.subfolders) }

/**
 * Folder browser UI.
 *
 * Structure:
 *   FolderBreadcrumb          — always shown (shows "Storage" at root)
 *   LibraryDivider
 *   [if not at root:]
 *     FolderPlayHeader        — Play + Shuffle for current folder tracks
 *     LibraryDivider
 *   LazyColumn:
 *     — FolderRow × N         — subfolders, alphabetical
 *     — SectionSpacer         — only if both folders AND tracks present
 *     — SongItem × M          — tracks at this level, sorted by sortMode
 *   Navigation row (always):
 *     [‹ up] [breadcrumb …] [sort ▾]
 *     Up chevron hidden at root. Sort dropdown hidden unless folder has tracks.
 */
@Composable
private fun FolderBrowserContent(
    folderTree: List<FolderNode>,
    currentFolderNode: FolderNode?,
    folderNavStack: List<String>,
    sortMode: SortMode,
    onSortModeChanged: (SortMode) -> Unit,
    currentPlayingUri: String?,
    onNavigateIntoFolder: (String) -> Unit,
    onNavigateFolderUp: () -> Unit,
    onNavigateFolderToRoot: () -> Unit,
    onNavigateFolderTo: (String) -> Unit,
    onPlayFolder: (List<Song>) -> Unit,
    onShuffleFolder: (List<Song>) -> Unit,
    onSongTap: (Song, List<Song>) -> Unit,
    // Selection state — owned by LibraryScreen, passed in so FolderBrowserContent can
    // render SelectionHeader and selection-aware SongItem/FolderRow.
    selectedIds: Set<Long>,
    setSelectedIds: (Set<Long>) -> Unit,
    inSelectionMode: Boolean,
    onPlaySelected: ((List<Song>) -> Unit)?,
    onPlayNext: ((List<Song>) -> Unit)?,
    onAppendToQueue: ((List<Song>) -> Unit)?,
    onAddToPlaylist: ((List<Song>) -> Unit)?,
    // Owned by LibraryScreen: the Folders list's scroll state and the
    // last-seen folder path, hoisted beside the Tracks `listState` so they outlive this composable.
    folderListState: LazyListState,
    lastSeenFolderPath: MutableState<String?>,
) {
    val voxDims = LocalVoxDimensions.current

    // Breadcrumb segments: leaf name of each path in the nav stack.
    val breadcrumbSegments = remember(folderNavStack) {
        folderNavStack.map { path -> path.substringAfterLast('/').ifEmpty { path } }
    }

    // Sorted track list — recomputed only when the node or sort mode changes.
    val folderTracks = remember(currentFolderNode, sortMode) {
        val tracks = currentFolderNode?.tracks ?: emptyList()
        val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
        when (sortMode) {
            SortMode.TITLE -> tracks.sortedWith(compareBy<Song, String>(collator) { it.title })
            SortMode.ARTIST -> tracks.sortedWith(
                compareBy<Song, String>(collator) { it.artist }.thenBy(collator) { it.title }
            )
            SortMode.ALBUM -> tracks.sortedWith(
                compareBy<Song, String>(collator) { it.album }
                    .thenBy { it: Song -> normalizedDiscNumber(it.discNumber) }
                    .thenBy { it: Song -> it.trackNumber ?: Int.MAX_VALUE }
                    .thenBy(collator) { it.title }
            )
            SortMode.FILENAME -> tracks.sortedWith(
                compareBy<Song, String>(collator) { it.fileName }.thenBy(collator) { it.title }
            )
            SortMode.TRACK_NUMBER -> tracks.sortedWith(folderTrackComparator(collator))
            else -> tracks // FOLDER, RECENT, and ALBUM_ARTIST not applicable in folder browser
        }
    }

    val displayFolders = currentFolderNode?.subfolders ?: folderTree
    val atRoot = currentFolderNode == null
    val showTracks = !atRoot && folderTracks.isNotEmpty()
    val showSpacer = displayFolders.isNotEmpty() && folderTracks.isNotEmpty()

    // Subfolder tracks, recursively gathered. Keyed only on `displayFolders` so that
    // sort-mode changes (which re-key `folderTracks`) do not trigger a full subtree
    // retraversal — the recursive walk is independent of the active track sort mode.
    // Bounds the cost of a giga-folder.
    // Sibling `collectTracksRecursive` callsite at the LazyColumn `items(displayFolders)`
    // FolderRow check (see `allFolderSelected` below) — keyed per-row on `folder`, not
    // `displayFolders`; intentionally narrower scope.
    val recursiveSubfolderTracks = remember(displayFolders) {
        collectTracksRecursive(displayFolders)
    }

    // All tracks reachable from the current view. Used by SelectionHeader totalCount,
    // "select all", and the folder Play / Shuffle header buttons.
    // The list shape — direct folderTracks ⧺ recursive
    // subfolder tracks — is shared with selection-mode "select all" at the SelectionHeader
    // callsites below; the downstream handlers (onPlayFolder vs onPlaySelected, etc.)
    // differ in scope-label and sort behavior, so this is list-construction symmetry only,
    // not behavioral parity.
    val allSelectableTracks = remember(folderTracks, recursiveSubfolderTracks) {
        folderTracks + recursiveSubfolderTracks
    }

    // Sort dropdown state — hoisted outside conditionals so it survives showTracks toggling.
    var showSortDropdown by remember { mutableStateOf(false) }

    // Suspend per-row title marquees while the folder list is flung.
    // Gated on THIS list's own scroll state, with the
    // post-settle debounce that keeps the stretch-overscroll recede from freezing (shared
    // helper — see rememberDebouncedMarqueeActive).
    val folderMarqueeActive = rememberDebouncedMarqueeActive(folderListState)
    // The reset runs here, on each entry, over the state LibraryScreen holds.
    FolderScrollResetEffect(folderListState, lastSeenFolderPath, currentFolderNode?.path)
    val letterIndexMap = remember(displayFolders) { buildFolderLetterIndex(displayFolders) }
    val railVisible = displayFolders.isNotEmpty()

    // Draggable scrollbar surface for the
    // Folder-browser leaf-folder state (no subfolders, just tracks). The
    // FastScrollSidebar's alphabet index covers SUBFOLDER NAMES only — it was
    // added
    // to handle a 1907-subfolder cohort. It does not cover the leaf-folder
    // case where the LazyColumn renders pure tracks with no subfolder index.
    // Sort-mode mutex with FastScrollSidebar holds by the `!railVisible`
    // clause — disjoint by code construction.
    val isFolderLeafScrubMode = !railVisible && folderTracks.isNotEmpty()
    val scrollbarGrabState = remember { mutableStateOf(false) }
    val scrollbarModifier = remember(isFolderLeafScrubMode, folderListState, scrollbarGrabState) {
        if (isFolderLeafScrubMode) Modifier.lazyVerticalScrollbar(
            state = folderListState,
            grabState = scrollbarGrabState,
        ) else Modifier
    }

    val listContentPadding = when {
        railVisible -> PaddingValues(end = 24.dp)
        // 14.dp = barWidth(4) + rightInset(4) + universal clearance(6).
        // Sub-bucket sentinel per Gripped Rail rev1.5 doctrine.
        isFolderLeafScrubMode -> PaddingValues(end = 14.dp)
        else -> PaddingValues()
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Header row — SelectionHeader when in selection mode, nav row otherwise.
        if (inSelectionMode) {
            SelectionHeader(
                selectedCount = selectedIds.size,
                totalCount = allSelectableTracks.size,
                onSelectAll = { setSelectedIds(allSelectableTracks.map { it.id }.toSet()) },
                onDeselectAll = { setSelectedIds(emptySet()) },
                onPlaySelected = {
                    val selected = allSelectableTracks.filter { it.id in selectedIds }
                    onPlaySelected?.invoke(selected)
                    setSelectedIds(emptySet())
                },
                onPlayNext = {
                    val selected = allSelectableTracks.filter { it.id in selectedIds }
                    onPlayNext?.invoke(selected)
                    setSelectedIds(emptySet())
                },
                onAppendToQueue = {
                    val selected = allSelectableTracks.filter { it.id in selectedIds }
                    onAppendToQueue?.invoke(selected)
                    setSelectedIds(emptySet())
                },
                onAddToPlaylist = if (onAddToPlaylist != null) {
                    {
                        val selected = allSelectableTracks.filter { it.id in selectedIds }
                        onAddToPlaylist.invoke(selected)
                        setSelectedIds(emptySet())
                    }
                } else null,
            )
        } else {
            // Navigation row: [up chevron] [breadcrumb …] [sort ▾]
            // Up chevron: visible when not at root; navigates one level up.
            // Breadcrumb: tail-anchored, non-scrolling; leading segments elide to "…"
            // (tappable, jumps to root) when the path exceeds the remaining width.
            // Sort button: visible only when inside a folder with tracks to sort.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Up chevron — hidden at root
                if (!atRoot) {
                    IconButton(
                        onClick = onNavigateFolderUp,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.NavigateBefore,
                            contentDescription = "Navigate up",
                            tint = WarmWhiteAccent,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(voxDims.horizontalPadding))
                }

                FolderBreadcrumb(
                    pathSegments = breadcrumbSegments,
                    onRootTap = onNavigateFolderToRoot,
                    onSegmentTap = { index -> onNavigateFolderTo(folderNavStack[index]) },
                    modifier = Modifier.weight(1f),
                )

                // Sort dropdown — only when inside a folder that has tracks
                if (showTracks) {
                    Box(modifier = Modifier.padding(end = voxDims.horizontalPadding)) {
                        Row(
                            modifier = Modifier
                                .clickable { showSortDropdown = true }
                                .border(1.dp, DimWhite.copy(alpha = 0.15f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = trackSortLabel(sortMode),
                                style = MaterialTheme.typography.labelMedium,
                                color = WarmWhiteAccent,
                            )
                            Icon(
                                imageVector = Icons.Filled.ArrowDropDown,
                                contentDescription = "Sort options",
                                tint = WarmWhiteAccent,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        androidx.compose.material3.DropdownMenu(
                            expanded = showSortDropdown,
                            onDismissRequest = { showSortDropdown = false },
                            containerColor = MatteBlack,
                            modifier = Modifier.auramiteBorderSmall(),
                        ) {
                            folderSortModes.forEach { mode ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = trackSortLabel(mode),
                                            color = if (mode == sortMode) WarmWhiteAccent else SoftWhite,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (mode == sortMode) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    },
                                    onClick = {
                                        onSortModeChanged(mode)
                                        showSortDropdown = false
                                    },
                                )
                            }
                        }
                    }
                } else {
                    Spacer(modifier = Modifier.width(voxDims.horizontalPadding))
                }
            }
        }

        LibraryDivider()

        // Play / Shuffle header — only when inside a folder, not in selection mode,
        // and at least one track is reachable from the current view (allSelectableTracks).
        if (!atRoot && !inSelectionMode && allSelectableTracks.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = voxDims.horizontalPadding + 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Asymmetric registers:
                // label = `folderTracks.size` (tracks visible in this folder view); the Play /
                // Shuffle buttons below operate on `allSelectableTracks` (tracks reachable from
                // here, including subfolders). Both surfaces speak truth from different registers.
                Text(
                    text = "${folderTracks.size} track${if (folderTracks.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite.copy(alpha = 0.7f),
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { onPlayFolder(allSelectableTracks) },
                    // .size(36.dp) removed — below 48dp touch-target floor
                    // (geometric.II.5). Material IconButton default 48dp target preserved.
                    // Same defect class as the tracks-header transport row (TM-009).
                ) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        contentDescription = "Play folder",
                        tint = WarmWhiteAccent,
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(
                    onClick = { onShuffleFolder(allSelectableTracks) },
                ) {
                    Icon(
                        Icons.Filled.Shuffle,
                        contentDescription = "Shuffle folder",
                        tint = WarmWhiteAccent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            LibraryDivider()
        }

        // Main content list
        Box(modifier = Modifier.weight(1f, fill = false)) {
            LazyColumn(
                state = folderListState,
                contentPadding = listContentPadding,  // chevron-occlusion fix, conditional
                modifier = Modifier
                    .fillMaxSize()
                    .then(scrollbarModifier),
            ) {
                // I1 invariant: folder items MUST remain the first block of this LazyColumn.
                // buildFolderLetterIndex returns indices into displayFolders; scrollToItem(index)
                // assumes those indices map directly to LazyColumn item positions. Inserting any
                // item (header, spacer, banner) before the folder items() block will silently
                // break the rail's landing semantics. If a leading item is added, also reindex.
                items(displayFolders, key = { it.path }) { folder ->
                    // Per-row recursive walk for the `allFolderSelected` check. Sibling
                    // to `recursiveSubfolderTracks` at the FolderBrowserContent scope above
                    // — that one walks ALL `displayFolders` (the view), this one walks ONE
                    // `folder` (the row). Cross-cited per cascade discipline.
                    val folderTracksRecursive = remember(folder) {
                        collectTracksRecursive(listOf(folder))
                    }
                    val allFolderSelected = folderTracksRecursive.isNotEmpty() &&
                        folderTracksRecursive.all { it.id in selectedIds }
                    FolderRow(
                        folder = folder,
                        isSelected = allFolderSelected,
                        onClick = if (inSelectionMode) {
                            {
                                val ids = folderTracksRecursive.map { it.id }.toSet()
                                setSelectedIds(
                                    if (allFolderSelected) selectedIds - ids else selectedIds + ids
                                )
                            }
                        } else {
                            { onNavigateIntoFolder(folder.path) }
                        },
                        onLongClick = if (!inSelectionMode && folderTracksRecursive.isNotEmpty()) {
                            {
                                setSelectedIds(
                                    selectedIds + folderTracksRecursive.map { it.id }.toSet()
                                )
                            }
                        } else null,
                    )
                }

                // Visual spacer between subfolders and tracks
                if (showSpacer) {
                    item(key = "section_spacer") {
                        Spacer(modifier = Modifier.height(8.dp))
                        LibraryDivider()
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                }

                // Track rows — selection-aware, matching TRACKS tab behaviour.
                if (!atRoot) {
                    items(folderTracks, key = { it.uri }) { song ->
                        SongItem(
                            song = song,
                            isPlaying = song.uri == currentPlayingUri,
                            isSelected = song.id in selectedIds,
                            marqueeActive = folderMarqueeActive,
                            onClick = {
                                if (inSelectionMode) {
                                    setSelectedIds(
                                        if (song.id in selectedIds) selectedIds - song.id
                                        else selectedIds + song.id
                                    )
                                } else {
                                    onSongTap(song, folderTracks)
                                }
                            },
                            onLongClick = {
                                setSelectedIds(
                                    if (song.id in selectedIds) selectedIds - song.id
                                    else selectedIds + song.id
                                )
                            },
                        )
                    }
                }
            }

            if (railVisible) {
                FastScrollSidebar(
                    letterIndexMap = letterIndexMap,
                    listState = folderListState,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }

            // Draggable scrollbar overlay
            // for leaf-folder track lists. Sort-mode mutex with FastScrollSidebar
            // above by code: railVisible ⇔ displayFolders.isNotEmpty() and
            // isFolderLeafScrubMode ⇔ (!railVisible && folderTracks.isNotEmpty())
            // are disjoint by construction. The alphabet rail exists because a
            // listener had a 1907-subfolder cohort; this
            // overlay closes the orthogonal navigation gap inside leaf folders.
            //
            // The `key(currentFolderNode)` wrapper is load-bearing: without it,
            // a user mid-drag who navigates leaf→leaf (back gesture +
            // re-descent while finger remains on the scrollbar) keeps the
            // overlay in composition and its awaitEachGesture coroutine
            // alive across the navigation. FolderScrollResetEffect (above; keyed on the
            // folder's path) fires scrollToItem(0) whenever the listener opens a
            // different folder; the overlay's
            // last-queued scrollToItem(targetItem, withinItem) from the drag
            // races against it through folderListState's MutatorMutex (which is
            // last-writer-wins-by-cancellation, NOT FIFO). The race outcome
            // is Compose-scheduler-dependent and could land the new folder at
            // the old drag position instead of item 0. Wrapping the overlay
            // in key(currentFolderNode) forces re-mount on every navigation —
            // fresh awaitEachGesture coroutine, no cross-navigation gesture
            // state, no race against the LaunchedEffect. The key is the node, not
            // its path, so a rescan that changes the folder's contents (an unequal
            // node, the same path) also re-mounts the overlay; no reset races it
            // now: that effect does not fire for a same-path node.
            if (isFolderLeafScrubMode) {
                key(currentFolderNode) {
                    LazyVerticalScrollbarOverlay(
                        state = folderListState,
                        isGrabbing = scrollbarGrabState,
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionHeader(
    selectedCount: Int,
    totalCount: Int,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    onPlaySelected: () -> Unit,
    onPlayNext: () -> Unit,
    onAppendToQueue: () -> Unit,
    onAddToPlaylist: (() -> Unit)? = null,
) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$selectedCount selected",
                style = MaterialTheme.typography.bodyMedium,
                color = WarmWhiteAccent,
            )
            TextButton(
                onClick = { if (selectedCount == totalCount) onDeselectAll() else onSelectAll() },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    if (selectedCount == totalCount) "Deselect All" else "Select All",
                    color = WarmWhiteAccent,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }

        val actionContentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        ) {
            TextButton(onClick = onPlaySelected, contentPadding = actionContentPadding) {
                Text("Play", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onPlayNext, contentPadding = actionContentPadding) {
                Text("Play Next", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onAppendToQueue, contentPadding = actionContentPadding) {
                Text("Add to Queue", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(
                onClick = { onAddToPlaylist?.invoke() },
                enabled = onAddToPlaylist != null,
                contentPadding = actionContentPadding,
            ) {
                Text(
                    "Add to Playlist",
                    color = if (onAddToPlaylist != null) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

// SectionHeaderRow owns the variable-alpha selection-mode background and the combinedClickable
// selection chrome. Inner VoxScreenHeader(rowTint = false) renders the canonical header form
// (glyph, typography, lux underline) without installing its own background. The outer Box
// applies DimWhite.copy(alpha = bgAlpha) — alpha is 0f outside selection mode (no tint at
// rest), 0.08f in selection mode, 0.15f when all sections selected.
// VoxScreenHeader owns the rest of the header body.
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SectionHeaderRow(
    text: String,
    inSelectionMode: Boolean = false,
    allSelected: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val bgAlpha = when {
        allSelected -> 0.15f
        inSelectionMode -> 0.08f
        else -> 0f
    }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(DimWhite.copy(alpha = bgAlpha))
            .then(
                if (onClick != null || onLongClick != null) {
                    Modifier.combinedClickable(
                        onClick = { onClick?.invoke() },
                        onLongClick = {
                            if (onLongClick != null) {
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                onLongClick()
                            }
                        },
                    )
                } else Modifier
            ),
    ) {
        // rowTint = false: SectionHeaderRow's outer Box owns the background; the component
        // must not double-apply a tint. VoxScreenHeader is the canonical rendering delegate.
        VoxScreenHeader(title = text, rowTint = false, lockAtFloor = true)
    }
}

// ---- View Mode Selector ----

@Composable
private fun ViewModeSelector(
    viewMode: LibraryViewMode,
    onViewModeChanged: (LibraryViewMode) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    // registry.L2 mode-selector tab strip zone: Row + weight(1f) per FilterChip so the
    // four peer options (Tracks / Artists / Albums / Folders) fill screen width at equal
    // 25% each. Label enforces maxLines=1 + Ellipsis as the canonical fallback for the
    // narrowest Compact bucket — equal-width coherence takes priority over natural-width
    // preservation. Compare filter-chip zone (LazyRow, natural widths, scrollable) which
    // governs unbounded dynamic pill sets.
    //
    // The strip does not iterate
    // LibraryViewMode.entries (that set now also contains ALBUM_ARTISTS, which is
    // presented under the Artists chevron rather than as its own top-level chip).
    // A curated top-level list of four peer chips;
    // the Artists chip is a dropdown trigger over {ARTISTS, ALBUM_ARTISTS}, mirroring
    // the Tracks-sort dropdown-trigger idiom (see the sort FilterChip + DropdownMenu
    // above in this file). Label stays the stable literal "Artists": a variable "Album Artists"
    // label cannot fit the equal-width chip at any bucket without marquee, which is a
    // registry.L2 canon violation. Active variant is denoted inside the dropdown by
    // WarmWhiteAccent + SemiBold (sort-menu precedent), not by mutating the chip label.
    val topLevelModes = remember { listOf(LibraryViewMode.TRACKS, LibraryViewMode.ARTISTS, LibraryViewMode.ALBUMS, LibraryViewMode.FOLDERS) }
    var showArtistsDropdown by remember { mutableStateOf(false) }
    val isArtistsFacetActive = viewMode == LibraryViewMode.ARTISTS || viewMode == LibraryViewMode.ALBUM_ARTISTS

    Row(
        modifier = Modifier
            .fillMaxWidth()
            // The sub-tab strip and this strip are both registry.L2 mode-strips stacked back to back, each
            // carrying a full spacerSm of vertical padding; a doubled gap reads as dead space between them.
            // This strip therefore carries NO top inset, so the inter-strip gap is a single spacerSm,
            // governed entirely by the sub-tab Row's own bottom padding (the header gap above the sub-tab strip
            // and the Streaming-path gap are both preserved).
            .padding(bottom = voxDims.spacerSm)
            .padding(horizontal = voxDims.horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        topLevelModes.forEach { mode ->
            if (mode == LibraryViewMode.ARTISTS) {
                Box(modifier = Modifier.weight(1f)) {
                    FilterChip(
                        modifier = Modifier.fillMaxWidth(),
                        selected = isArtistsFacetActive,
                        onClick = { showArtistsDropdown = true },
                        // Chevron OVERLAID at the chip's right edge (Box + CenterEnd), NOT the M3
                        // trailingIcon slot — the slot's fixed ~26dp overhead was truncating "Artists".
                        // The label reserves only a slim 12dp on the right so the word fits, and the
                        // chevron is pinned to the edge and nudged outward to the chip's rim.
                        label = {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Artists",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 12.dp),
                                )
                                Icon(
                                    imageVector = Icons.Filled.ArrowDropDown,
                                    contentDescription = "Artist grouping options",
                                    modifier = Modifier
                                        .align(Alignment.CenterEnd)
                                        .offset(x = 6.dp)
                                        .size(16.dp),
                                )
                            }
                        },
                    )
                    androidx.compose.material3.DropdownMenu(
                        expanded = showArtistsDropdown,
                        onDismissRequest = { showArtistsDropdown = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorderSmall(),
                    ) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Artists",
                                    color = if (viewMode == LibraryViewMode.ARTISTS) WarmWhiteAccent else SoftWhite,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (viewMode == LibraryViewMode.ARTISTS) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            onClick = {
                                onViewModeChanged(LibraryViewMode.ARTISTS)
                                showArtistsDropdown = false
                            },
                        )
                        androidx.compose.material3.DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Album Artists",
                                    color = if (viewMode == LibraryViewMode.ALBUM_ARTISTS) WarmWhiteAccent else SoftWhite,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (viewMode == LibraryViewMode.ALBUM_ARTISTS) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            onClick = {
                                onViewModeChanged(LibraryViewMode.ALBUM_ARTISTS)
                                showArtistsDropdown = false
                            },
                        )
                    }
                }
            } else {
                FilterChip(
                    modifier = Modifier.weight(1f),
                    selected = viewMode == mode,
                    onClick = { onViewModeChanged(mode) },
                    label = {
                        Text(
                            text = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
    }
}

// ---- Artist List ----

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ArtistListContent(
    artists: List<ArtistSummary>,
    allSongs: List<Song>,
    onArtistTap: (String) -> Unit,
    onPlaySelected: ((List<Song>) -> Unit)? = null,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    stripArticle: Boolean = false,   // NEW — trailing defaulted parameter (Kotlin convention)
    /**
     * Facet-aware context-menu scope.
     * When `true` (rendering the [LibraryViewMode.ALBUM_ARTISTS] roster), the
     * long-press context menu's track scope resolves via [Song.effectiveAlbumArtist]
     * instead of raw [Song.artist], matching the drill-in (`onArtistTap`/nav) convention
     * exactly. Default `false` preserves the ARTISTS call site byte-for-byte.
     */
    isAlbumArtistFacet: Boolean = false,
) {
    if (artists.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("The Archives hold no artists.", style = MaterialTheme.typography.bodyLarge, color = DimWhite)
        }
        return
    }

    val listState = rememberLazyListState()
    val letterIndexMap = remember(artists, stripArticle) {
        val map = mutableMapOf<Char, Int>()
        artists.forEachIndexed { index, artist ->
            val sortCh = articleAwareSortKey(artist.name, stripArticle).firstOrNull()?.uppercaseChar() ?: return@forEachIndexed
            val letter = if (sortCh.isLetter()) sortCh else '#'    // PRESERVE existing non-letter bucket
            if (letter !in map) map[letter] = index
        }
        map
    }

    var contextMenuArtist by remember { mutableStateOf<String?>(null) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val voxDims = LocalVoxDimensions.current

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(end = 24.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(artists, key = { it.name }) { artist ->
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { onArtistTap(artist.name) },
                                onLongClick = {
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                    contextMenuArtist = artist.name
                                },
                            )
                            .padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        coil3.compose.SubcomposeAsyncImage(
                            model = artist.albumArtUri,
                            contentDescription = artist.name,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            loading = { AlbumArtPlaceholder() },
                            error = { AlbumArtPlaceholder() },
                            modifier = Modifier
                                .size(48.dp)
                                .background(MatteBlack, RoundedCornerShape(6.dp))
                                .border(0.5.dp, DimWhite.copy(alpha = 0.08f), RoundedCornerShape(6.dp)),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = artist.name,
                                style = MaterialTheme.typography.bodyLarge,
                                color = SoftWhite,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${artist.albumCount} ${if (artist.albumCount == 1) "album" else "albums"} \u00B7 ${artist.trackCount} ${if (artist.trackCount == 1) "track" else "tracks"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = DimWhite,
                            )
                        }
                    }
                    if (contextMenuArtist == artist.name) {
                        val artistSongs = remember(allSongs, artist.name, isAlbumArtistFacet) {
                            if (isAlbumArtistFacet) {
                                allSongs.filter { matchesArtist(it.effectiveAlbumArtist(), artist.name) }
                            } else {
                                allSongs.filter { matchesArtist(it.artist, artist.name) }
                            }
                        }
                        TrackContextMenu(
                            expanded = true,
                            onDismiss = { contextMenuArtist = null },
                            onPlay = { onPlaySelected?.invoke(artistSongs) },
                            onPlayNext = { onPlayNext?.invoke(artistSongs) },
                            onAddToQueue = { onAppendToQueue?.invoke(artistSongs) },
                            onAddToPlaylist = onAddToPlaylist?.let { callback -> { callback(artistSongs) } },
                        )
                    }
                }
            }
        }

        if (artists.size >= 50) {
            FastScrollSidebar(
                letterIndexMap = letterIndexMap,
                listState = listState,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

// ---- Album List ----

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun AlbumListContent(
    albums: List<AlbumSummary>,
    allSongs: List<Song>,
    onAlbumTap: (Long) -> Unit,
    onPlaySelected: ((List<Song>) -> Unit)? = null,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAppendToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
) {
    if (albums.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("The Archives hold no albums.", style = MaterialTheme.typography.bodyLarge, color = DimWhite)
        }
        return
    }

    val listState = rememberLazyListState()
    val letterIndexMap = remember(albums) {
        val map = mutableMapOf<Char, Int>()
        albums.forEachIndexed { index, album ->
            val ch = album.albumName.firstOrNull()?.uppercaseChar() ?: return@forEachIndexed
            val letter = if (ch.isLetter()) ch else '#'
            if (letter !in map) map[letter] = index
        }
        map
    }

    var contextMenuAlbumId by remember { mutableStateOf<Long?>(null) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val voxDims = LocalVoxDimensions.current

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(end = 24.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(albums, key = { "${it.albumName}_${it.albumId}" }) { album ->
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { onAlbumTap(album.albumId) },
                                onLongClick = {
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                    contextMenuAlbumId = album.albumId
                                },
                            )
                            .padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        coil3.compose.SubcomposeAsyncImage(
                            model = album.albumArtUri,
                            contentDescription = album.albumName,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            loading = { AlbumArtPlaceholder() },
                            error = { AlbumArtPlaceholder() },
                            modifier = Modifier
                                .size(56.dp)
                                .background(MatteBlack, RoundedCornerShape(6.dp))
                                .border(0.5.dp, DimWhite.copy(alpha = 0.08f), RoundedCornerShape(6.dp)),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = album.albumName,
                                style = MaterialTheme.typography.bodyLarge,
                                color = SoftWhite,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            Text(
                                text = album.artistName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${album.trackCount} ${if (album.trackCount == 1) "track" else "tracks"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = DimWhite.copy(alpha = 0.7f),
                            )
                        }
                        // Trailing fidelity stamp.
                        // Right-justified, intrinsic width — the name/artist
                        // Column above takes weight(1f) and ellipsizes; this trailing slot never
                        // reserves fixed dp. Sits inside the row's own horizontal padding; the
                        // LazyColumn's contentPadding(end = 24.dp) (LibraryScreen.kt:2552)
                        // already reserves the FastScrollSidebar's footprint — no new padding
                        // math needed here.
                        if (album.fidelity != null) {
                            Spacer(modifier = Modifier.width(voxDims.spacerXs))
                            FidelityStamp(fidelity = album.fidelity)
                        }
                    }
                    if (contextMenuAlbumId == album.albumId) {
                        // Re-resolve, not dismiss. A mid-flight album re-split can land while this menu is
                        // open: `allSongs` (live libraryFeed) updates one recomposition before the
                        // derived `albums` rows catch up, so for a frame the row still shows the
                        // pre-split `album.albumId` while `allSongs` already carries the tracks under
                        // their successor id. A same-frame tap that read a memoized closure would
                        // dispatch `onPlay(emptyList())` — a silent queue-wipe no-op.
                        //
                        // `resolveAlbumSongs()` re-resolves at DISPATCH time against the current
                        // `allSongs`/`album.albumId` (rows iterate live `albums`, so the row's id is
                        // always the current one). The empty-guard is the ordering clause: an
                        // unresolved (empty) tap is a no-op, never an empty-list dispatch — so a
                        // same-frame tap during the skew window cannot fire. The menu stays open
                        // (it is not dismissed).
                        TrackContextMenu(
                            expanded = true,
                            onDismiss = { contextMenuAlbumId = null },
                            onPlay = { resolveContextMenuAlbumSongs(allSongs, album.albumId)?.let { onPlaySelected?.invoke(it) } },
                            onPlayNext = { resolveContextMenuAlbumSongs(allSongs, album.albumId)?.let { onPlayNext?.invoke(it) } },
                            onAddToQueue = { resolveContextMenuAlbumSongs(allSongs, album.albumId)?.let { onAppendToQueue?.invoke(it) } },
                            onAddToPlaylist = onAddToPlaylist?.let { callback ->
                                { resolveContextMenuAlbumSongs(allSongs, album.albumId)?.let { callback(it) } }
                            },
                        )
                    }
                }
            }
        }

        if (albums.size >= 50) {
            FastScrollSidebar(
                letterIndexMap = letterIndexMap,
                listState = listState,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

@Composable
private fun AlbumArtPlaceholder() {
    VinylGroovePlaceholder(
        modifier = Modifier.fillMaxSize(),
        cornerRadius = 6f,
    )
}

// ---- Empty States ----

@Composable
private fun EmptyLibraryState(
    hasMediaPermission: Boolean,
    libraryScanCompleted: Boolean,
    onGrantAndRescan: (() -> Unit)?,
) {
    // Two variants share the "Silence holds." title and the ♪ icon:
    //   - Before permission grant OR before the first scan completes: the
    //     welcome/invitation body prompts the user to grant dominion.
    //   - After a scan has completed and the library is empty: the honest
    //     "archives are empty, tap to rescan" body.
    val voxDims = LocalVoxDimensions.current
    val showArchivesEmpty = hasMediaPermission && libraryScanCompleted
    val bodyText = if (showArchivesEmpty) {
        "The Archives are empty. Tap to scan."
    } else {
        "The system speaks in fragments. Direct the Engine to the folders holding your audio — the rite shall close every gap, and your reliquary shall stand whole."
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = if (onGrantAndRescan != null) {
                Modifier
                    .clickable(onClick = { onGrantAndRescan.invoke() }, role = Role.Button)
                    .semantics(mergeDescendants = true) { contentDescription = "Perform the Rite" }
            } else Modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "\u266A",
                style = MaterialTheme.typography.headlineMedium,
                color = DimWhite.copy(alpha = 0.3f),
            )
            // 16.dp → voxDims.spacerMd per registry.S2.
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            Text(
                "Silence holds.",
                style = MaterialTheme.typography.bodyLarge,
                color = SoftWhite,
                textAlign = TextAlign.Center,
            )
            // 8.dp → voxDims.spacerSm per registry.S2.
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Text(
                bodyText,
                style = MaterialTheme.typography.bodyMedium,
                color = DimWhite,
                textAlign = TextAlign.Center,
                // padding(horizontal = 32.dp): optical centering inset for empty-state body text — not screen-edge structural.
                modifier = Modifier.padding(horizontal = 32.dp),
            )
            if (onGrantAndRescan != null) {
                Spacer(modifier = Modifier.height(16.dp))
                FilledTonalButton(
                    onClick = onGrantAndRescan,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                        contentColor = WarmWhiteAccent,
                    ),
                    shape = RoundedCornerShape(voxDims.spacerXs),
                ) {
                    Text("Perform the Rite", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun NoSearchResultsState(query: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "The archives yield nothing for \"$query\".",
            style = MaterialTheme.typography.bodyLarge,
            color = DimWhite,
        )
    }
}


// NetworkSourcesSection and NetworkServerRow were never landed on main (Step 6a dropped
// them per D7). Network sources are now surfaced exclusively via the Streaming sub-tab
// rendered by StreamingLibraryContent (I37). StreamingLibraryContent always renders an
// explicit empty-state (I38).
