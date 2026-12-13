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

import androidx.compose.animation.Crossfade
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.voxmachinaaudio.player.data.BitPerfectScanner
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.FromFolderGate
import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.data.rooted.RootedDisplayState
import com.voxmachinaaudio.player.ui.viewmodel.RootedExport
import com.voxmachinaaudio.player.data.rooted.RootedPickerModel
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollView
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import com.voxmachinaaudio.player.ui.components.LuxBodyDivider
import com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.VoxSelectionHeader
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.DisabledDimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState
import com.voxmachinaaudio.player.ui.augury.AuguryShelfState
import com.voxmachinaaudio.player.ui.augury.components.AuguryDisclosureCard
import com.voxmachinaaudio.player.ui.augury.components.SubThresholdFooter
import com.voxmachinaaudio.player.ui.viewmodel.ControlRole
import com.voxmachinaaudio.player.ui.viewmodel.PlaylistCardControl
import com.voxmachinaaudio.player.ui.viewmodel.PlaylistCardKind
import com.voxmachinaaudio.player.ui.viewmodel.PlaylistHeaderControl
import com.voxmachinaaudio.player.ui.viewmodel.PlaylistTransferMode
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import com.voxmachinaaudio.player.ui.viewmodel.TransferKind
import com.voxmachinaaudio.player.ui.viewmodel.TransferState
import com.voxmachinaaudio.player.ui.viewmodel.TransferSummaryTexts
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.ShelfOrderSettle
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/** [PlaylistTransferMode.cardControl]'s answer for a control the [kind] is known to carry. */
private fun roleOf(
    kind: PlaylistCardKind,
    control: PlaylistCardControl,
    selectionMode: Boolean,
    transfer: TransferState,
    selectable: Boolean = true,
): ControlRole = checkNotNull(PlaylistTransferMode.cardControl(kind, control, selectionMode, transfer, selectable)) {
    "$kind has no $control"
}

/**
 * Playlist list screen — shows smart playlists (Bit-Perfect Capable)
 * and manual user playlists.
 *
 * **The export selection mode.** [exportSelection] is the mode and
 * its selection in one value — `null` is off, a list (even an empty one) is on with those playlist
 * ids — owned by the host, which replaces the list on every change. In the mode the New · Import ·
 * Export row gives way to a sticky selection header, a manual card's tap and long-press toggle its
 * selection, and every other control is suspended. Every enabled and role decision comes from
 * [PlaylistTransferMode]; this screen holds no rule of its own. [transfer] is the ViewModel's
 * transfer state: while Working the header and every toggle are disabled.
 *
 * **Seeds are not truth.** [allSongs] and [manualPlaylists] start as empty
 * seeds. Until [songsLoaded] (the library table has been read) the screen states nothing that needs
 * the library: no ghost triangle or popup on a card, no "The archives are empty" line, no "N tracks"
 * count (the line keeps one text line of height, blank). Until [playlistsLoaded] it does not say "No rites have been
 * inscribed." Both default to true for a caller with no seed (a preview, a test); afterwards the
 * predicates are unchanged, and a song truly absent shows as unavailable the moment the library has
 * been read.
 *
 * **Folder playlists.** [rootedRules] are the stored rules (drive the cards,
 * so a name and its folder show at once), [rootedScrolls] the derived views (looked up by id; a rule with no
 * view yet is a Pending card). They compose only once [rootedLoaded] or [rootedUnreadable] (the
 * group sits below the manual cards, and both wait for the same first truth, so neither the divider nor the group pops
 * in under cards already shown). The empty line is keyed on no manual
 * playlists AND no rules AND a store that could be read. Every rooted input is defaulted, so a caller with
 * no folder playlists (a preview, the tablet diagnostic) renders what it always did.
 *
 * **Order and delete.** A manual or folder card is dragged by its leading handle
 * (at once) or by a long-press on its body, and only among the cards of its own group; the order is written ONCE, at
 * the settle edge, through [onReorderManual] or [onReorderRooted], and the group shows the settled order until the
 * store shows it (`ShelfOrderSettle`). A store that does not take it is told through [onShelfOrderFailed]. Delete is
 * a swipe from end to start, which raises the same confirmation dialog as the long-press once did; the long-press
 * is the drag's. In the export mode, and while a group's write is pending, the cards render no drag modifier and their
 * swipe box has its gestures disabled (it stays composed, so no card's content is re-parented), and the handle stays,
 * dimmed, with no pointer node.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun PlaylistListScreen(
    hasDac: Boolean,
    deviceName: String?,
    bitPerfectTracks: List<Song>,
    scanProgress: BitPerfectScanner.ScanProgress?,
    manualPlaylists: List<PlaylistRepository.Playlist>,
    allSongs: List<Song>,
    songsLoaded: Boolean = true,
    playlistsLoaded: Boolean = true,
    onPopulateBitPerfect: () -> Unit,
    onClearBitPerfect: () -> Unit,
    onBitPerfectTap: () -> Unit,
    onManualPlaylistTap: (PlaylistRepository.Playlist) -> Unit,
    onPlayPlaylist: (PlaylistRepository.Playlist) -> Unit = {},
    onShufflePlaylist: (PlaylistRepository.Playlist) -> Unit = {},
    onDeletePlaylist: (PlaylistRepository.Playlist) -> Unit = {},
    onCreatePlaylist: (String) -> Unit,
    onImport: (() -> Unit)? = null,
    onFromFolder: (() -> Unit)? = null,
    fromFolderGate: FromFolderGate = FromFolderGate.AVAILABLE,
    rootedRules: List<RootedScroll> = emptyList(),
    rootedScrolls: RootedScrolls = RootedScrolls.Loading,
    rootedLoaded: Boolean = true,
    rootedUnreadable: Boolean = false,
    // NULL until the folder tree has spoken (its empty seed is not "no folders"); the cards read it as 6a until then.
    folderTree: List<FolderNode>? = emptyList(),
    // THE one removable-volume count (RootedDisplayPath.removableCountOf over the tree and every rule), computed once
    // by the host and shared with the picker and the dialog, so a volume label never reads two ways.
    removableCount: Int = RootedDisplayPath.removableCountOf(folderTree.orEmpty(), rootedRules),
    onRootedTap: (RootedScroll) -> Unit = {},
    onPlayRooted: (RootedScrollView) -> Unit = {},
    onShuffleRooted: (RootedScrollView) -> Unit = {},
    onDeleteRooted: (RootedScroll) -> Unit = {},
    // The settled order of a group's card ids, written once at the settle edge; the store's typed answer. A caller that
    // passes neither (a preview, the tablet diagnostic) gets "Unchanged", so a drag there simply settles back.
    onReorderManual: suspend (List<String>) -> ShelfOrderResult = { ShelfOrderResult.Unchanged },
    onReorderRooted: suspend (List<String>) -> ShelfOrderResult = { ShelfOrderResult.Unchanged },
    // A reorder the store did not take: the host tells it (the group has already gone back to the stored order).
    onShelfOrderFailed: () -> Unit = {},
    // Gated on non-null like onImport: a caller that passes neither (the tablet diagnostic preview)
    // renders the same buttons as before.
    onExport: (() -> Unit)? = null,
    exportSelection: List<String>? = null,
    transfer: TransferState = TransferState.Idle,
    onToggleExportSelection: (String) -> Unit = {},
    onExportSelectAll: () -> Unit = {},
    onExportDeselectAll: () -> Unit = {},
    onExportConfirm: () -> Unit = {},
    onExportCancel: () -> Unit = {},
    auguryShelfState: AuguryShelfState = AuguryShelfState.Loading,
    // Nullable seed: null = prefs not yet
    // resolved → AuguryDisclosureCard holds the AnimatedVisibility composition gate closed
    // until DataStore emits, eliminating the cold-launch first-frame collapsed flash.
    disclosureExpanded: Boolean? = null,
    onAuguryDisclosureToggle: () -> Unit = {},
    onAuguryCardTap: (AuguryCardRenderState) -> Unit = {},
    onAuguryPlay: (AuguryCardRenderState) -> Unit = {},
    onAuguryShuffle: (AuguryCardRenderState) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var playlistToDelete by remember { mutableStateOf<PlaylistRepository.Playlist?>(null) }
    var rootedToDelete by remember { mutableStateOf<RootedScroll?>(null) }
    // O(1) song lookup — built once per library change, avoids O(n) find per playlist item.
    val songMap = remember(allSongs) { allSongs.associateBy { it.id } }
    val voxDims = LocalVoxDimensions.current
    val selectionMode = exportSelection != null
    val selectedIds = remember(exportSelection) { exportSelection?.toHashSet().orEmpty() }
    val working = transfer as? TransferState.Working
    // A Working transfer outside the mode is an import; inside it, the export.
    val workingKind = if (selectionMode) TransferKind.EXPORT else TransferKind.IMPORT
    val rootedSettled = rootedLoaded || rootedUnreadable
    val rootedViewsById = remember(rootedScrolls) {
        (rootedScrolls as? RootedScrolls.Ready)?.views?.associateBy { it.rule.id }.orEmpty()
    }
    // What an export may write: the SAME list the host prunes against and the ViewModel writes from
    // (RootedExport.exportable), so what can be selected here is what is exported.
    val exportable = remember(manualPlaylists, rootedScrolls, rootedUnreadable) {
        RootedExport.exportable(manualPlaylists, rootedScrolls, rootedUnreadable)
    }
    val exportableIds = remember(exportable) { exportable.mapTo(HashSet()) { it.id } }
    fun headerEnabled(control: PlaylistHeaderControl) = PlaylistTransferMode.headerControl(
        control = control,
        selectionMode = selectionMode,
        selectedCount = exportSelection?.size ?: 0,
        exportableCount = exportable.size,
        transfer = transfer,
    )

    // The list state is hoisted (and so stays saveable) so the reorderable state can bind to it.
    val listState = rememberLazyListState()
    // The same gate as Library: including reorder auto-scroll and the recede settle window.
    val marqueeActive = rememberDebouncedMarqueeActive(listState)
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val folderGroup = remember { ShelfGroupState() }
    val manualGroup = remember { ShelfGroupState() }
    val folderStoreOrder = remember(rootedRules) { rootedRules.map { it.id } }
    val manualStoreOrder = remember(manualPlaylists) { manualPlaylists.map { it.id } }
    val rootedRulesById = remember(rootedRules) { rootedRules.associateBy { it.id } }
    val manualById = remember(manualPlaylists) { manualPlaylists.associateBy { it.id } }
    // What the async glue below reads: the latest composition's values, never the ones it was launched with. The
    // manual group is always readable: its flow does not complete (the ViewModel's collector has no `catch`, so a throw
    // ends the process, not the flow), and a store that cannot be parsed parses to no cards, so no window can open over it.
    val folderFeed by rememberUpdatedState(ShelfFeed(folderStoreOrder, !rootedUnreadable, onReorderRooted))
    val manualFeed by rememberUpdatedState(ShelfFeed(manualStoreOrder, true, onReorderManual))
    val currentOnShelfOrderFailed by rememberUpdatedState(onShelfOrderFailed)
    // The group a card is lifted from, while one is: the other group's cards are then excluded as swap targets.
    var liftedGroup by remember { mutableStateOf<ShelfGroup?>(null) }
    // Counts the moves, so a drag whose start and end fall in one conflated snapshot is still seen to end (E-3a).
    var moveTick by remember { mutableIntStateOf(0) }
    // The cards whose delete was confirmed: each collapses over its own height, then is deleted through the host.
    var deletingKeys by remember { mutableStateOf(emptySet<String>()) }

    fun groupOf(group: ShelfGroup) = if (group == ShelfGroup.FOLDER) folderGroup else manualGroup
    fun feedOf(group: ShelfGroup) = if (group == ShelfGroup.FOLDER) folderFeed else manualFeed

    // The settle edge of a group (lock §5.1.6): the window opens synchronously, so no frame shows the old order between
    // the drop and the window; the write is then awaited and its typed answer decides the window. The answer is
    // evaluated against the group's LATEST flow value (the flow may have ticked before the answer arrived).
    fun settle(group: ShelfGroup, settledIds: List<String>) {
        val state = groupOf(group)
        val feed = feedOf(group)
        val step = ShelfOrderSettle.settle(state.window, settledIds, feed.readable)
        state.window = step.window
        val write = step.write ?: return
        scope.launch {
            val result = feed.reorder(write)
            val latest = feedOf(group)
            val answer = ShelfOrderSettle.answered(state.window, result, latest.storeOrder, latest.readable)
            state.window = answer.window
            if (answer.told) currentOnShelfOrderFailed()
        }
    }

    // Delete, confirmed: the card collapses over its own height; the delete is then made through the host from this
    // scope (not the card's, which the list may dispose). A card the store still shows a while after that is shown again
    // (the delete was not taken), never left invisible.
    fun confirmDelete(key: String, delete: () -> Unit) {
        deletingKeys = deletingKeys + key
        scope.launch {
            delay(DELETE_SETTLE_MS)
            delete()
            delay(DELETE_VISIBLE_WAIT_MS)
            deletingKeys = deletingKeys - key
        }
    }

    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        // Confinement, model layer (I-AS-1): by key, against the order each group shows now; a target in the other
        // group or in no group is refused here even if the visual exclusion below lags a frame.
        val move = resolveShelfMove(
            from.key, to.key, folderGroup.shown(folderFeed.storeOrder), manualGroup.shown(manualFeed.storeOrder),
        ) ?: return@rememberReorderableLazyListState
        // Reconcile is held off from the first move, in both groups (lock §5.1.5).
        folderGroup.freeze(folderFeed.storeOrder)
        manualGroup.freeze(manualFeed.storeOrder)
        val state = groupOf(move.group)
        state.tracker.onMove { state.mirror.toList() }
        moveTick++
        state.mirror.add(move.to, state.mirror.removeAt(move.from))
    }
    // The settle edge is read from the library's drag state, the same collect the detail page uses; the trackers of
    // the two groups share it, and the group that was not dragged nets no change and answers null (lock §5.1.4).
    LaunchedEffect(reorderState) {
        snapshotFlow { reorderState.isAnyItemDragging to moveTick }.collect { (dragging, _) ->
            if (dragging) {
                folderGroup.freeze(folderFeed.storeOrder)
                manualGroup.freeze(manualFeed.storeOrder)
            }
            val folderSettled = folderGroup.tracker.onDragState(dragging, folderGroup.shown(folderFeed.storeOrder).toList())
            val manualSettled = manualGroup.tracker.onDragState(dragging, manualGroup.shown(manualFeed.storeOrder).toList())
            if (!dragging) {
                // Open each window BEFORE the group stops being frozen, in this one step.
                folderSettled?.let { settle(ShelfGroup.FOLDER, it) }
                manualSettled?.let { settle(ShelfGroup.MANUAL, it) }
                folderGroup.frozen = false
                manualGroup.frozen = false
                liftedGroup = null
            }
        }
    }
    ShelfWindowTick(folderGroup, folderStoreOrder, !rootedUnreadable)
    ShelfWindowTick(manualGroup, manualStoreOrder, true)
    // Whether each group's cards glide to a new place (the card's `animateItemModifier`, below): only while a drag is in
    // progress or the group's window is open, and a moment after. The frozen
    // flag holds from the drag's first move to the step that opens the window, so there is no frame between the two.
    val folderGlide = remember(reorderState, folderGroup) {
        ShelfGlide { reorderState.isAnyItemDragging || folderGroup.frozen || folderGroup.busy }
    }
    val manualGlide = remember(reorderState, manualGroup) {
        ShelfGlide { reorderState.isAnyItemDragging || manualGroup.frozen || manualGroup.busy }
    }
    ShelfGlideKeeper(folderGlide)
    ShelfGlideKeeper(manualGlide)

    // One card's gestures (lock §5.1, §5.3, §5.4): a drag modifier only where the card's DRAG role is NORMAL and its
    // group is not busy, swipe gestures only where SWIPE is. Elsewhere the card has no drag modifier and a disabled swipe
    // box (always composed), and its handle (always composed, so nothing shifts) is dimmed and carries no pointer node.
    fun ReorderableCollectionItemScope.gesturesOf(kind: PlaylistCardKind, group: ShelfGroup, lifted: Boolean): CardGestures {
        val idle = !groupOf(group).busy
        val dragLive = idle && roleOf(kind, PlaylistCardControl.DRAG, selectionMode, transfer) == ControlRole.NORMAL
        val swipeLive = idle && roleOf(kind, PlaylistCardControl.SWIPE, selectionMode, transfer) == ControlRole.NORMAL
        // The lift by a hold: carried by the body's three carriers and ALSO by the handle, so a still hold
        // on the handle lifts with the same haptic and its consumed up cannot open the playlist.
        val lift = if (dragLive) {
            Modifier.longPressDraggableHandle(
                onDragStarted = {
                    liftedGroup = group
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                },
                onDragStopped = { liftedGroup = null },
            )
        } else {
            Modifier
        }
        return CardGestures(
            lifted = lifted,
            dragLive = dragLive,
            swipeLive = swipeLive,
            // Two detectors on the handle's one node. The hold (`lift`) is chained LAST, so it is the innermost and sees every
            // event first (the Main pass runs inner to outer): once a hold has lifted the card it consumes each move, and the
            // vertical detector, which cancels on a consumed event, can never start a second drag; before a hold completes,
            // a vertical move past slop is claimed by the vertical detector, and the hold sees that consumption on the Final
            // pass and gives up. Exactly one of the two ever starts (the C3 dual-start check; the library's `draggingItemKey`
            // is set by that one start alone). Both are built only under `dragLive`, so the export mode and a pending window
            // leave the handle with no pointer node at all.
            handle = if (dragLive) {
                Modifier.draggableHandle(
                    onDragStarted = { liftedGroup = group },
                    onDragStopped = { liftedGroup = null },
                    dragGestureDetector = VerticalPressDrag,
                ).then(lift)
            } else {
                Modifier
            },
            body = lift,
        )
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().padding(horizontal = voxDims.horizontalPadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- SMART section ----
        // Migrated to VoxScreenHeader; 8.dp spacer → voxDims.spacerSm.
        item {
            VoxScreenHeader(title = "SMART", lockAtFloor = true)
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        item {
            BitPerfectCard(
                hasDac = hasDac,
                deviceName = deviceName,
                trackCount = bitPerfectTracks.size,
                scanProgress = scanProgress,
                hasLibrary = allSongs.isNotEmpty(),
                libraryPending = !songsLoaded,
                onPopulate = onPopulateBitPerfect,
                onClear = onClearBitPerfect,
                onTap = onBitPerfectTap,
                selectionMode = selectionMode,
                transfer = transfer,
            )
        }

        // Augury shelf.
        // Renders below BitPerfectCard.
        // Loading: nothing additional rendered (BitPerfect alone).
        // SubThreshold: single ceremonial footer line.
        // Shelves: a single AuguryDisclosureCard bordered-row sibling to BitPerfectCard
        //   that contains the up-to-8 augury cards inside its expanded body.
        //   Border-grow containment — the cards live inside the disclosure's bordered
        //   Column, not as separate LazyColumn items. Hidden cards are excluded from
        //   the cards list (honest absence); when ALL cards are hidden the
        //   disclosure row is suppressed and SubThresholdFooter renders in its place
        //   so the "new rites unlock with time" message reaches post-threshold devices
        //   whose library hasn't yet produced a shelf.
        when (val augury = auguryShelfState) {
            is AuguryShelfState.Loading -> { /* nothing — BitPerfect alone */ }

            is AuguryShelfState.SubThreshold -> {
                item(key = "augury_sub_threshold") {
                    SubThresholdFooter()
                }
            }

            is AuguryShelfState.Shelves -> {
                if (augury.cards.isNotEmpty()) {
                    item(key = "augury_disclosure") {
                        AuguryDisclosureCard(
                            marqueeActive = marqueeActive,
                            cards = augury.cards,
                            expanded = disclosureExpanded,
                            onExpandToggle = onAuguryDisclosureToggle,
                            onCardTap = onAuguryCardTap,
                            onCardPlay = onAuguryPlay,
                            onCardShuffle = onAuguryShuffle,
                            // Suspended in the export mode (§5.4.2): disabled, never swallowed, no alpha recede.
                            enabled = roleOf(
                                PlaylistCardKind.AUGURY, PlaylistCardControl.DISCLOSURE_TOGGLE, selectionMode, transfer,
                            ) != ControlRole.SUSPENDED,
                            cardsEnabled = listOf(
                                PlaylistCardControl.TAP, PlaylistCardControl.PLAY, PlaylistCardControl.SHUFFLE,
                            ).all { roleOf(PlaylistCardKind.AUGURY, it, selectionMode, transfer) != ControlRole.SUSPENDED },
                        )
                    }
                } else {
                    item(key = "augury_sub_threshold") {
                        SubThresholdFooter()
                    }
                }
            }
        }

        // ---- MY PLAYLISTS section ----
        // Migrated to VoxScreenHeader; hardcoded spacers removed.
        item {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            VoxScreenHeader(title = "MY PLAYLISTS", lockAtFloor = true)
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            if (!selectionMode) {
                // New · From Folder · Import · Export as labelSmall action chips, voxDims spacers (registry.S1). The row is a
                // pair-wrap FlowRow of two fixed pairs ([New, From Folder] and [Import, Export]): registry.L2 "Header
                // action row", allowed per registry.L4. The pairs wrap whole, as a centred 2 + 2 at Compact and as one
                // row where all four fit (figures in the registry row). A null member shrinks its pair; an empty pair
                // is not composed; no chip is ever clipped.
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HeaderRowChip("New", headerEnabled(PlaylistHeaderControl.NEW)) { showCreateDialog = true }
                        if (onFromFolder != null) {
                            HeaderRowChip(
                                RootedScrollTexts.FROM_FOLDER_LABEL,
                                headerEnabled(PlaylistHeaderControl.FROM_FOLDER) && fromFolderGate == FromFolderGate.AVAILABLE,
                                onFromFolder,
                            )
                        }
                    }
                    if (onImport != null || onExport != null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onImport != null) {
                                HeaderRowChip("Import", headerEnabled(PlaylistHeaderControl.IMPORT), onImport)
                            }
                            if (onExport != null) {
                                HeaderRowChip("Export", headerEnabled(PlaylistHeaderControl.EXPORT), onExport)
                            }
                        }
                    }
                }
                // An import in flight (the mode is off): its status stands under the disabled row.
                if (working != null) {
                    Text(
                        text = TransferSummaryTexts.working(workingKind, working),
                        style = MaterialTheme.typography.labelSmall,
                        color = WarmWhiteAccent,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (onFromFolder != null && fromFolderGate == FromFolderGate.EMPTY_TREE) {
                    // A PERSISTENT reason for a dimmed From Folder (the library is settled and holds no folder),
                    // in the Working line's slot and dimmer (registry.C1); Working outranks it. A transient wait
                    // gets no line: it would flash at every cold start. An unreadable store's reason is the
                    // group slot's own line just below.
                    Text(
                        text = RootedScrollTexts.FROM_FOLDER_EMPTY,
                        style = MaterialTheme.typography.labelSmall,
                        color = DimWhite,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // ---- Export selection header (§5.4.2) ----
        // The one stickyHeader in the codebase: it stays reachable at the foot of a long list. OPAQUE
        // (MatteBlack, the Scaffold's own colour) because cards scroll beneath it. VoxScreenHeader
        // ("MY PLAYLISTS") above remains a section label; this is a declared deviation from the detail
        // screen's whole-header swap (registry.H1 / H5).
        if (selectionMode) {
            stickyHeader(key = "export_selection_header") {
                Column(modifier = Modifier.fillMaxWidth().background(MatteBlack)) {
                    val allSelected = selectedIds.size == exportable.size
                    VoxSelectionHeader(
                        selectedCount = selectedIds.size,
                        totalCount = exportable.size,
                        onSelectAll = onExportSelectAll,
                        onDeselectAll = onExportDeselectAll,
                        selectionEnabled = headerEnabled(
                            if (allSelected) PlaylistHeaderControl.DESELECT_ALL else PlaylistHeaderControl.SELECT_ALL,
                        ),
                        actions = {
                            if (working != null) {
                                // The visible working state replaces the action row. It holds the row's
                                // 48dp touch-target height, centred, so the pinned header neither shrinks
                                // when Working begins nor jumps when it ends.
                                Text(
                                    text = TransferSummaryTexts.working(workingKind, working),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WarmWhiteAccent,
                                    modifier = Modifier.heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically),
                                )
                            } else {
                                HeaderRowButton(
                                    "Export", headerEnabled(PlaylistHeaderControl.EXPORT_SELECTED), onExportConfirm,
                                )
                                HeaderRowButton("Cancel", headerEnabled(PlaylistHeaderControl.CANCEL), onExportCancel)
                            }
                        },
                    )
                    Text(
                        text = TransferSummaryTexts.EXPORT_PROMPT,
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerSm),
                    )
                }
            }
        }

        if (!playlistsLoaded || !rootedSettled) {
            // The empty seeds, not the listener's playlists: render nothing, then compose on the first truth. Both
            // groups wait for the same one, so the divider and the folder group do not pop in below manual cards
            // already shown.
        } else {
            if (manualPlaylists.isEmpty()) {
                if (rootedRules.isEmpty() && !rootedUnreadable) {
                    item {
                        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                            contentAlignment = Alignment.Center) {
                            Text("No rites have been inscribed.", color = DimWhite, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            } else {
                val manualShown = manualGroup.shown(manualStoreOrder).mapNotNull { manualById[it] }
                items(manualShown, key = { shelfKey(ShelfGroup.MANUAL, it.id) }) { playlist ->
                    val key = shelfKey(ShelfGroup.MANUAL, playlist.id)
                    val resolvedSongs = playlist.songIds.mapNotNull { songMap[it] }
                    // Zero until the library has been read, stored Ghosts included (the detail page hides them
                    // while pending too): then the stored count plus the entries whose song has left the library.
                    val totalGhosts = cardGhostCountOf(playlist.ghostCount, playlist.songIds, { songMap.containsKey(it) }, songsLoaded)
                    // Confinement, visual layer: while a folder card is lifted these are not swap targets.
                    ReorderableItem(reorderState, key = key, enabled = liftedGroup.let { it == null || it == ShelfGroup.MANUAL }, animateItemModifier = shelfItemMotion(manualGlide)) { isDragging ->
                        val gestures = gesturesOf(PlaylistCardKind.MANUAL, ShelfGroup.MANUAL, isDragging)
                        DeleteSwipe(
                            live = gestures.swipeLive,
                            pending = playlistToDelete?.id == playlist.id,
                            collapsing = key in deletingKeys,
                            onSwiped = { playlistToDelete = playlist },
                        ) {
                            ManualPlaylistCard(
                                marqueeActive = marqueeActive,
                                name = playlist.name,
                                trackCount = resolvedSongs.size,
                                countPending = !songsLoaded,
                                ghostCount = totalGhosts,
                                artUris = resolvedSongs.mapNotNull { it.albumArtUri },
                                onClick = { onManualPlaylistTap(playlist) },
                                onPlay = { onPlayPlaylist(playlist) },
                                onShuffle = { onShufflePlaylist(playlist) },
                                selectionMode = selectionMode,
                                selected = playlist.id in selectedIds,
                                transfer = transfer,
                                onToggleSelection = { onToggleExportSelection(playlist.id) },
                                gestures = gestures,
                            )
                        }
                    }
                }
            }
            val dividerShown = manualPlaylists.isNotEmpty() && (rootedUnreadable || rootedRules.isNotEmpty())
            // Equal gaps above and below the folder header: under a divider the header item has no leading spacer, and the
            // divider has no trailing one, so card to line, line to title and underline to card are each one list gap
            // and one spacer. The unreadable row keeps the divider's trailing spacer; a header with no divider keeps its own.
            val headerUnderDivider = dividerShown && !rootedUnreadable
            if (dividerShown) {
                item(key = "rooted_divider") {
                    Column(modifier = Modifier.testTag("rooted_divider")) {
                        Spacer(modifier = Modifier.height(voxDims.spacerSm))
                        LuxBodyDivider()
                        if (!headerUnderDivider) Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    }
                }
            }
            if (rootedUnreadable) {
                // The store cannot be read: say so, in the group's slot. It is never "no folder playlists".
                item(key = "rooted_unreadable") { RootedUnreadableRow() }
            } else if (rootedRules.isNotEmpty()) {
                item(key = "rooted_header") {
                    if (!headerUnderDivider) Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    VoxScreenHeader(title = RootedScrollTexts.GROUP_HEADER, lockAtFloor = true)
                    Spacer(modifier = Modifier.height(voxDims.spacerSm))
                }
                // The group shows its mirror while a drag or a pending write holds it, else the store's order.
                val folderShown = folderGroup.shown(folderStoreOrder).mapNotNull { rootedRulesById[it] }
                items(folderShown, key = { shelfKey(ShelfGroup.FOLDER, it.id) }) { rule ->
                    val key = shelfKey(ShelfGroup.FOLDER, rule.id)
                    // Confinement, visual layer: while a manual card is lifted these are not swap targets.
                    ReorderableItem(reorderState, key = key, enabled = liftedGroup.let { it == null || it == ShelfGroup.FOLDER }, animateItemModifier = shelfItemMotion(folderGlide)) { isDragging ->
                        val gestures = gesturesOf(PlaylistCardKind.ROOTED, ShelfGroup.FOLDER, isDragging)
                        val view = rootedViewsById[rule.id]
                        DeleteSwipe(
                            live = gestures.swipeLive,
                            pending = rootedToDelete?.id == rule.id,
                            collapsing = key in deletingKeys,
                            onSwiped = { rootedToDelete = rule },
                        ) {
                            RootedPlaylistItem(
                                marqueeActive = marqueeActive,
                                rule = rule,
                                view = view,
                                removableCount = removableCount,
                                folderTree = folderTree,
                                selectionMode = selectionMode,
                                selected = rule.id in selectedIds,
                                transfer = transfer,
                                exportable = rule.id in exportableIds,
                                onTap = { onRootedTap(rule) },
                                onPlay = { view?.let(onPlayRooted) },
                                onShuffle = { view?.let(onShuffleRooted) },
                                onToggleSelection = { onToggleExportSelection(rule.id) },
                                gestures = gestures,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreatePlaylistDialog(
            existingNames = manualPlaylists.map { it.name }.toSet(),
            onConfirm = { name ->
                onCreatePlaylist(name)
                showCreateDialog = false
            },
            onDismiss = { showCreateDialog = false },
        )
    }

    playlistToDelete?.let { playlist ->
        DeletePlaylistDialog(
            playlistName = playlist.name,
            onConfirm = {
                // The card collapses, then the delete is made (confirmDelete). Every other way this dialog leaves
                // returns the swiped card to rest (DeleteSwipe), so the next swipe raises it again (I-AS-4).
                confirmDelete(shelfKey(ShelfGroup.MANUAL, playlist.id)) { onDeletePlaylist(playlist) }
                playlistToDelete = null
            },
            onDismiss = { playlistToDelete = null },
        )
    }

    // A folder playlist's delete: the same dialog and swipe, its own body (the manual body's "cannot be
    // undone" is false here: the playlist can be made again with From Folder, and no file is touched).
    rootedToDelete?.let { rule ->
        DeletePlaylistDialog(
            playlistName = rule.name,
            body = RootedScrollTexts.deleteBody(rule.name),
            onConfirm = {
                confirmDelete(shelfKey(ShelfGroup.FOLDER, rule.id)) { onDeleteRooted(rule) }
                rootedToDelete = null
            },
            onDismiss = { rootedToDelete = null },
        )
    }
}

// ---- Bit-Perfect Card ----

@Composable
private fun BitPerfectCard(
    hasDac: Boolean,
    deviceName: String?,
    trackCount: Int,
    scanProgress: BitPerfectScanner.ScanProgress?,
    hasLibrary: Boolean = true,
    libraryPending: Boolean = false,
    onPopulate: () -> Unit,
    onClear: () -> Unit,
    onTap: () -> Unit,
    selectionMode: Boolean = false,
    transfer: TransferState = TransferState.Idle,
) {
    val isPopulated = trackCount > 0
    val isScanning = scanProgress != null
    // The export selection mode suspends the card's tap, Populate and Clear (§5.4.2): disabled, never
    // swallowed. No alpha recede — the card's `.alpha(0.7f)` below already means "no DAC connected".
    fun suspended(control: PlaylistCardControl) =
        roleOf(PlaylistCardKind.BIT_PERFECT, control, selectionMode, transfer) == ControlRole.SUSPENDED

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MatteBlack.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .border(1.dp, BadgeBitPerfect.copy(alpha = if (hasDac) 0.4f else 0.18f), RoundedCornerShape(12.dp))
            .clickable(enabled = isPopulated && !suspended(PlaylistCardControl.TAP)) { onTap() }
            .padding(16.dp)
            .alpha(if (hasDac) 1f else 0.7f),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("◈", color = BadgeBitPerfect, fontSize = 18.sp)
            Spacer(modifier = Modifier.width(8.dp))
            Text("BIT-PERFECT CAPABLE", style = MaterialTheme.typography.labelLarge,
                color = BadgeBitPerfect, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
            if (hasDac && isPopulated) {
                Spacer(modifier = Modifier.width(8.dp))
                val pulse = rememberInfiniteTransition(label = "bpPulse")
                val pulseAlpha by pulse.animateFloat(0.3f, 1f,
                    infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Reverse),
                    label = "bpAlpha")
                Box(modifier = Modifier.size(6.dp).alpha(pulseAlpha)
                    .background(BadgeBitPerfect, CircleShape))
            }
        }

        if (hasDac && deviceName != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(deviceName, style = MaterialTheme.typography.bodySmall, color = LocalTextContrastColors.current.lead,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        Spacer(modifier = Modifier.height(8.dp))

        when {
            !hasDac -> Text("Connect a conduit to discover which hymns\ncan be delivered without compromise.",
                style = MaterialTheme.typography.bodySmall, color = LocalTextContrastColors.current.secondary)
            isScanning -> {
                Text("Scanning: ${scanProgress!!.current} / ${scanProgress.total}",
                    style = MaterialTheme.typography.bodySmall, color = BadgeBitPerfect)
                Spacer(modifier = Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { scanProgress.current.toFloat() / scanProgress.total.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = BadgeBitPerfect,
                    trackColor = DimWhite.copy(alpha = 0.15f),
                )
            }
            isPopulated -> {
                Text("$trackCount ${if (trackCount == 1) "track" else "tracks"}", style = MaterialTheme.typography.bodyMedium, color = SoftWhite)
                Spacer(modifier = Modifier.height(8.dp))
                val clearEnabled = !suspended(PlaylistCardControl.CLEAR)
                TextButton(onClick = onClear, enabled = clearEnabled) {
                    Text("Clear", color = if (clearEnabled) DimWhite else DisabledDimWhite, fontSize = 12.sp)
                }
            }
            libraryPending -> {
                // The library is still its empty seed: neither "Populate" nor "The archives are empty"
                // is yet true. The slot keeps the height of the Populate button, so nothing shifts against
                // that branch only. It is taller than the "The archives are empty" line, so if the library
                // proves empty the card SHRINKS by the difference.
                val slot = LocalMinimumInteractiveComponentSize.current
                Spacer(modifier = Modifier.height(if (slot.isSpecified) slot else 0.dp))
            }
            else -> {
                if (hasLibrary) {
                    val populateEnabled = !suspended(PlaylistCardControl.POPULATE)
                    TextButton(onClick = onPopulate, enabled = populateEnabled) {
                        Text(
                            "Populate",
                            color = if (populateEnabled) BadgeBitPerfect else DisabledDimWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    Text("The archives are empty. Nothing to consecrate.",
                        style = MaterialTheme.typography.bodySmall, color = LocalTextContrastColors.current.secondary)
                }
            }
        }
    }
}

// ---- Manual Playlist Card ----

/** The amber glyph a card may carry beside its title, and the two texts it speaks: its a11y description and its popup. */
private data class CardWarning(val a11y: String, val popup: String)

/** A group's latest store order, readability and write, as the async glue of the screen reads them (never the values it was launched with). */
private class ShelfFeed(
    val storeOrder: List<String>,
    val readable: Boolean,
    val reorder: suspend (List<String>) -> ShelfOrderResult,
)

/**
 * One card's reorder and swipe wiring, decided by the screen from the card's roles
 * ([PlaylistTransferMode]) and its group's window: [handle] is what the leading handle carries (the vertical press drag
 * and the hold that lifts, two detectors on its one node), and [body] the hold alone, which the card's art, title and
 * count line carry (not Play, Shuffle or the warning glyph; both empty where the card's DRAG is not NORMAL, or its group is
 * busy); [dragLive] says which way the handle is drawn;
 * [swipeLive] says whether the swipe box's gestures are enabled (the box itself is always composed); [lifted] tints it.
 */
private class CardGestures(
    val lifted: Boolean,
    val dragLive: Boolean,
    val swipeLive: Boolean,
    val handle: Modifier,
    val body: Modifier,
) {
    companion object {
        /** A card with no reorder and no swipe at all (a caller that is not the list). */
        val None = CardGestures(lifted = false, dragLive = false, swipeLive = false, handle = Modifier, body = Modifier)
    }
}

/** The card's corner (the shape its fill, border, lift tint and the swipe's delete layer all share). */
private val CardCorner = 10.dp

/** Collapse of a confirmed delete: the tween's length, then 10ms past it so the card has finished shrinking before the store removes it. */
private const val DELETE_COLLAPSE_MS = 250
private const val DELETE_SETTLE_MS = 260L

/** How long a confirmed card may linger in the store's list before it is shown again (the delete was not taken). */
private const val DELETE_VISIBLE_WAIT_MS = 2_000L

/**
 * The card of a manual playlist, and (with [kind] = [PlaylistCardKind.ROOTED] and, where the state says so, a
 * [warning] and a [statusText]) of a folder playlist: ONE card, so the two cannot drift apart. A manual card
 * passes none of those and renders exactly what it always did.
 *
 * [statusText] replaces the count line (a folder playlist's NoTracks line, or the reason it cannot be exported
 * in the mode). [selectable] is false for a card with nothing to export: its tap and long-press are then
 * suspended in the mode and it installs no toggle.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ManualPlaylistCard(
    name: String,
    trackCount: Int,
    countPending: Boolean = false,
    ghostCount: Int = 0,
    artUris: List<String>,
    onClick: () -> Unit,
    onPlay: () -> Unit = {},
    onShuffle: () -> Unit = {},
    selectionMode: Boolean = false,
    selected: Boolean = false,
    transfer: TransferState = TransferState.Idle,
    onToggleSelection: () -> Unit = {},
    kind: PlaylistCardKind = PlaylistCardKind.MANUAL,
    selectable: Boolean = true,
    warning: CardWarning? = null,
    statusText: String? = null,
    gestures: CardGestures = CardGestures.None,
    marqueeActive: Boolean = true,
) {
    val haptic = LocalHapticFeedback.current
    var showGhostPopup by remember { mutableStateOf(false) }

    // Every role comes from PlaylistTransferMode. In the export mode a tap or a long-press
    // TOGGLES the card's selection (library parity) — unless a transfer is Working, which suspends
    // both. Every other control (Play, Shuffle, the ghost glyph) is SUSPENDED in the mode, and on this
    // SELECTABLE card such a control installs NO tap handler of its own (the glyph below attaches its
    // clickable only when not suspended; Play and Shuffle render as inert icons, see CardActionButton),
    // so a tap on its area reaches the card's toggle. The card's own tap and long-press, SUSPENDED while
    // a transfer is Working, stay a disabled combinedClickable that deliberately swallows the tap (I10:
    // no toggle lies beneath it). A merely `enabled = false` clickable or IconButton would still
    // swallow it: foundation 1.10.5's ClickableNode.onPointerEvent (Clickable.kt:909-935, the live path
    // under the default ComposeFoundationFlags) consumes the down at :923 and the up at :932, each ahead of
    // the `if (enabled)` that follows it (proven on device).
    // A folder playlist with nothing to export (Pending or NoTracks) is not selectable: its tap and
    // long-press are suspended in the mode like a Working transfer's, and its reason stands in the status
    // line. The BIT-PERFECT card and the Augury shelf are not selectable: their suspended controls have no
    // toggle to fall through to, so they stay plain `enabled = false` controls.
    fun role(control: PlaylistCardControl) = roleOf(kind, control, selectionMode, transfer, selectable)
    val tapRole = role(PlaylistCardControl.TAP)
    val longPressRole = role(PlaylistCardControl.LONG_PRESS)
    val playEnabled = trackCount > 0 && role(PlaylistCardControl.PLAY) != ControlRole.SUSPENDED
    val shuffleEnabled = trackCount > 0 && role(PlaylistCardControl.SHUFFLE) != ControlRole.SUSPENDED
    val shape = RoundedCornerShape(CardCorner)
    // The amber glyph: a folder playlist's own state, else a manual playlist's unavailable tracks.
    val glyph = warning ?: if (ghostCount > 0) {
        CardWarning(
            a11y = "$ghostCount unavailable ${if (ghostCount != 1) "tracks" else "track"}",
            popup = "This playlist includes $ghostCount song${if (ghostCount != 1) "s" else ""}\nnot available on this device.",
        )
    } else {
        null
    }

    // The card's modifier order, outermost first, decides which node sees a down first:
    //   ReorderableItem (its placement is shelfItemMotion: a spring only while the group is reordered; no pointer node) >
    //   DeleteSwipe (collapse frame) > SwipeToDismissBox (horizontal; always composed, its gestures
    //   enabled only while the swipe is live) > this Column:
    //   [lifted: opaque base], fill, [lifted: tint], [selected: tint], border, combinedClickable
    //   (tap; a long-click only as the export mode's selection toggle).
    // The body long-press drag is NOT on the Column. It rides on three of its children, the art, the title and the
    // count line, so Play, Shuffle and the warning glyph, which
    // are children with their own clickables, are never under it: a long-press that begins on one of them is theirs and
    // lifts nothing. (A detector chained before the clickable on the Column could not be guarded instead: the clickable
    // would then be the inner node, and it consumes every down, so a detector that required an unconsumed down would
    // never start, even on the art.) The three carriers are STABLE nodes, a Box around the art, the title Text and a Box
    // around the count line, each present for as long as the card is: a carrier that left composition in the middle of a
    // gesture (the crossfade's outgoing cover, or the count slot's branch being swapped) would drop the lift and so
    // leave the up unconsumed, and the Column's tap would open the playlist.
    // Pointer events reach the innermost node first. On a child the drag's detector waits out the long-press timeout and
    // gives up if the finger moves or lifts first; a completed long-press then drags and consumes the motion, AND the up
    // that ends it (the stock detector consumes the up of a drag it ends gracefully), so the Column's clickable, which saw
    // the same down, never sees a tap: a hold released in place lifts and drops the card without opening it, and the
    // tap needs no guard of its own (witnessed in real time by PlaylistListShelfRealTimeTest). A detector
    // on the Column itself would be OUTER to the clickable, which would see the up first and open the playlist: that is
    // the hazard the scoping avoids. A horizontal motion past touch slop before the timeout is claimed by the swipe box
    // around the card, a vertical one by the list's scroll. The leading handle is also a child, innermost, and carries TWO
    // detectors on its one node: the vertical press drag, which claims a VERTICAL motion at once and leaves a
    // horizontal one to the swipe (VerticalPressDrag), and the same hold as the body's, chained last so it sees each event
    // first. A still hold on the handle therefore lifts the card with the body's haptic and its consumed up cannot open the
    // playlist; a vertical move before the timeout starts the press drag alone; and once a hold has lifted the card its
    // consumption stops the press drag from starting a second one (see gesturesOf). A tap on the handle, which neither
    // detector consumes, still reaches the Column's clickable and opens the playlist, as it always has (outside the
    // export mode, where it toggles). In the export mode and while the group's write is pending every drag modifier is
    // empty and the swipe box is still composed (so mode-only changes do not re-parent this card or reset its marquee)
    // but has its gestures disabled, which lays no consuming pointer node, so only the clickable remains. List scrolling,
    // including reorder auto-scroll, deliberately suspends/restarts the marquee.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // A lifted card is opaque beneath its translucent fill, so the cards it is carried over do not show through.
            // A card at rest adds no modifier.
            .then(if (gestures.lifted) Modifier.background(MatteBlack, shape) else Modifier)
            .background(MatteBlack.copy(alpha = 0.45f), shape)
            // A lifted card is tinted WarmWhiteAccent at 0.15 over its own shape, as the detail page's lifted row
            // is. A card at rest adds no modifier.
            .then(if (gestures.lifted) Modifier.background(WarmWhiteAccent.copy(alpha = 0.15f), shape) else Modifier)
            // A selected card draws its tint in the card's own shape, over the rest fill and under the
            // border (the border is not covered). Unselected cards add no modifier at all, so they are
            // pixel-identical to rest. No check glyph, no border change.
            .then(if (selected) Modifier.background(WarmWhiteAccent.copy(alpha = 0.12f), shape) else Modifier)
            .border(1.dp, DimWhite.copy(alpha = 0.10f), shape)
            .combinedClickable(
                enabled = tapRole != ControlRole.SUSPENDED,
                onClick = if (tapRole == ControlRole.SELECTION_TOGGLE) onToggleSelection else onClick,
                // Out of the mode the long-press is the drag's (Delete is the swipe), so the clickable has none.
                onLongClick = when (longPressRole) {
                    ControlRole.SELECTION_TOGGLE -> ({
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggleSelection()
                    })
                    ControlRole.SUSPENDED, ControlRole.NORMAL -> null
                },
            ),
    ) {
        Row(
            // No start padding: the 12dp it was is absorbed into the handle's 48dp footprint (lock §5.1.1).
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DragHandleSlot(live = gestures.dragLive, drag = gestures.handle)
            // The art's body-drag carrier is this Box, not the images inside: CyclingPlaylistArt crossfades between
            // covers and removes the outgoing image from composition 800ms into each swap, and a carrier that leaves
            // composition mid-gesture drops the lift and lets the tap through.
            Box(modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).then(gestures.body)) {
                CyclingPlaylistArt(artUris = artUris, modifier = Modifier.fillMaxSize())
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Title marquee: long user-authored playlist names marquee rather than
                    // ellipsize, as on the AuguryCard / AuguryDisclosureCard surfaces
                    // (iterations = Int.MAX_VALUE).
                    // weight(1f, fill = false): the title takes only the width the warning glyph leaves
                    // it, so a long name marquees inside that width and the glyph is never squeezed or
                    // wrapped.
                    Text(name, style = MaterialTheme.typography.bodyLarge, color = SoftWhite,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false)
                            // Keep marquee's unbounded text measurement while suppressed: removal changes line metrics.
                            .basicMarquee(iterations = if (marqueeActive) Int.MAX_VALUE else 0)
                            .then(gestures.body))
                    if (glyph != null) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Box {
                            // The Engine's warning glyph (Icons.Outlined.WarningAmber in WarningAmber,
                            // as ErrorRow / ServerStatusRow / the detail count line).
                            // Touch: the clickable is attached ONLY when the control is not SUSPENDED
                            // (the role() comment above gives the reason): with no pointer node at all in
                            // the export selection mode, the tap falls through to the card's toggle.
                            // The 48dp floor (geometric.II.5) is Compose's own minimum-touch-target hit
                            // region for a clickable smaller than 48dp - NOT minimumInteractiveComponentSize(),
                            // which would grow this title row to 48dp and the card from about 64dp to about 80dp
                            // (+16dp: the card is already 64dp from the 48dp Play/Shuffle buttons plus its 8dp
                            // padding, but a 48dp title row over the ~16dp count line makes the text column 64dp).
                            // On the glyph's right edge the adjacent Play IconButton's direct hit outranks
                            // the glyph's enlarged region, so there the target is smaller than 48dp.
                            val ghostTappable = role(PlaylistCardControl.GHOST_WARNING) != ControlRole.SUSPENDED
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = glyph.a11y,
                                tint = WarningAmber,
                                modifier = Modifier
                                    .size(LocalVoxDimensions.current.glyphSm)
                                    .then(
                                        if (ghostTappable) {
                                            Modifier.clickable(role = Role.Button) { showGhostPopup = true }
                                        } else {
                                            Modifier
                                        },
                                    ),
                            )
                            DropdownMenu(
                                expanded = showGhostPopup,
                                onDismissRequest = { showGhostPopup = false },
                                modifier = Modifier
                                    .background(MatteBlack, RoundedCornerShape(4.dp))
                                    .auramiteBorderSmall()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    glyph.popup,
                                    color = DimWhite,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                // The count line's body-drag carrier is this Box, which stays whichever of the three lines it holds: the
                // line is swapped when the library finishes loading (pending blank to count) or the state changes, and a
                // carrier replaced mid-gesture would drop the lift.
                Box(modifier = gestures.body) {
                    if (statusText != null) {
                        // A folder playlist's state line (NoTracks, or the reason it cannot be exported in the mode).
                        Text(statusText, style = MaterialTheme.typography.bodySmall, color = DimWhite)
                    } else if (countPending) {
                        // The library is unread, so "0 tracks" would be false: a blank line of the same style
                        // holds the slot, hidden from accessibility.
                        Text(
                            PENDING_BLANK,
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    } else {
                        Text("$trackCount ${if (trackCount == 1) "track" else "tracks"}", style = MaterialTheme.typography.bodySmall, color = DimWhite)
                    }
                }
            }
            CardActionButton(
                icon = Icons.Filled.PlayArrow,
                contentDescription = "Play",
                iconSize = 22.dp,
                suspended = role(PlaylistCardControl.PLAY) == ControlRole.SUSPENDED,
                enabled = playEnabled,
                onClick = onPlay,
            )
            CardActionButton(
                icon = Icons.Filled.Shuffle,
                contentDescription = "Shuffle",
                iconSize = 20.dp,
                suspended = role(PlaylistCardControl.SHUFFLE) == ControlRole.SUSPENDED,
                enabled = shuffleEnabled,
                onClick = onShuffle,
            )
        }
    }
}

/**
 * A folder playlist's card (the shared card, kind ROOTED), its state read from the one display state. Members:
 * the count, Play and Shuffle. Pending (no view yet, or none and the library not settled): a blank count,
 * Play and Shuffle dim, no glyph, no empty text (I4). NoTracks: the amber glyph and its line. The card does not
 * show the folder path: the detail page carries the rule line. A member on an unreachable root (the view's own
 * `unavailable`) raises the same glyph and popup the manual card raises for an unavailable track.
 */
@Composable
private fun RootedPlaylistItem(
    rule: RootedScroll,
    view: RootedScrollView?,
    removableCount: Int,
    folderTree: List<FolderNode>?,
    selectionMode: Boolean,
    selected: Boolean,
    transfer: TransferState,
    exportable: Boolean,
    onTap: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onToggleSelection: () -> Unit,
    gestures: CardGestures,
    marqueeActive: Boolean = true,
) {
    val state = RootedScrollViews.displayState(view)
    val members = view?.members.orEmpty()
    // At most eight distinct covers: the art cycles through a handful, never thousands of URIs.
    val artUris = remember(view) { members.asSequence().mapNotNull { it.albumArtUri }.distinct().take(8).toList() }
    val unavailable = view?.unavailable?.size ?: 0
    val leaf = RootedDisplayPath.leafName(rule.folder, removableCount)
    val warning = when {
        state == RootedDisplayState.NO_TRACKS -> {
            val absent = RootedPickerModel.noTracksVariant(rule, folderTree) == RootedPickerModel.NoTracksVariant.ABSENT
            CardWarning(
                a11y = RootedScrollTexts.NO_TRACKS_CARD,
                popup = if (absent) RootedScrollTexts.noTracksAbsent(leaf) else RootedScrollTexts.NO_TRACKS_CARD,
            )
        }
        unavailable > 0 -> CardWarning(
            a11y = RootedScrollTexts.unavailableA11y(unavailable),
            popup = RootedScrollTexts.unavailablePopup(unavailable),
        )
        else -> null
    }
    val statusText = when {
        selectionMode && !exportable ->
            if (state == RootedDisplayState.NO_TRACKS) RootedScrollTexts.EXPORT_REASON_NO_TRACKS else RootedScrollTexts.EXPORT_REASON_PENDING
        state == RootedDisplayState.NO_TRACKS -> RootedScrollTexts.NO_TRACKS_CARD
        else -> null
    }
    ManualPlaylistCard(
        name = rule.name,
        trackCount = members.size,
        countPending = state == RootedDisplayState.PENDING,
        artUris = artUris,
        onClick = onTap,
        onPlay = onPlay,
        onShuffle = onShuffle,
        selectionMode = selectionMode,
        selected = selected,
        transfer = transfer,
        onToggleSelection = onToggleSelection,
        kind = PlaylistCardKind.ROOTED,
        selectable = exportable,
        warning = warning,
        statusText = statusText,
        gestures = gestures,
        marqueeActive = marqueeActive,
    )
}

/**
 * A card's leading drag handle: the `DragHandle` glyph at 24dp in
 * [DimWhite] (the recessive token) inside a 48dp footprint (Geometric Canon II.5). A plain [Box] carrying [drag]
 * (`draggableHandle` with the vertical press drag, and the `longPressDraggableHandle` hold), never the detail page's
 * `IconButton` with its empty click handler: that clickable would swallow
 * a tap, and in the export mode a tap here must reach the card's toggle. Where the drag is not live (the mode, or a pending
 * write) [drag] is empty, so the handle carries NO pointer node, and it is drawn in [DisabledDimWhite]. It is always
 * composed, so no card's content shifts when the mode or a write begins or ends. It merges its own description, so it
 * is its own node, not part of the card's read-out.
 */
@Composable
private fun DragHandleSlot(live: Boolean, drag: Modifier) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics(mergeDescendants = true) { if (!live) disabled() }
            .then(drag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.DragHandle,
            contentDescription = "Drag to reorder",
            tint = if (live) DimWhite else DisabledDimWhite,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * The swipe-to-delete frame of a card, the grammar of the detail page's
 * `SwipeToDismissSongItem`: a swipe from end to start raises the confirmation ([onSwiped]), Cancel, a tap on the scrim
 * and Back return the card to rest, and Confirm collapses it.
 *
 * - **The box is composed in EVERY state**: the card's content has one parent
 *   for as long as the card lives, so a change of [live] never re-parents it and its state (the art's crossfade, the
 *   title's `basicMarquee` position) is kept across non-scrolling reorder and export-mode-only changes. List scrolling,
 *   including reorder auto-scroll, intentionally suspends/restarts the marquee.
 *   A card collapsing after a confirm also keeps its swiped offset, so a window that opens within the collapse does not
 *   redraw it at rest.
 * - **[live] false** (the export mode, or the group's write is pending): the box's `gesturesEnabled` is false. Its
 *   `anchoredDraggable` node stays attached but does nothing with a pointer event and consumes none (foundation 1.10.5,
 *   `Draggable.kt` `DragGestureNode.onPointerEvent` :530-548: the work lies behind `if (enabled)`, and no `consume()`
 *   lies outside it), so the tap or long-press of the card's own clickable, which is INSIDE the box, still reaches the
 *   card's selection toggle. This is not a disabled clickable: a draggable keeps no consume-before-the-check.
 * - **The delete layer** is drawn in the DRAW phase, from the swipe offset, only in the strip the card has uncovered
 *   (width |offset|, at the trailing edge), clipped to the card's corner shape; at offset zero nothing is drawn, so a card at rest is
 *   pixel-identical to one with no box. It reads neither `currentValue` (it flips only past the threshold) nor
 *   `requireOffset()` in composition (it throws before layout).
 * - **[pending]** is whether this card is the hoisted dialog's target. A card that has raised the dialog and finds it
 *   no longer pending, and is not [collapsing] (the confirm), is reset to rest: that covers Cancel, the scrim, Back
 *   and the dialog leaving for any other reason, and the next swipe raises it again.
 * - **[collapsing]** (the delete was confirmed): the card shrinks to zero over its OWN measured height and fades; the
 *   host deletes it after the tween.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeleteSwipe(
    live: Boolean,
    pending: Boolean,
    collapsing: Boolean,
    onSwiped: () -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    var measuredHeightPx by remember { mutableIntStateOf(0) }
    val collapseHeight by animateDpAsState(
        targetValue = if (collapsing) 0.dp else with(density) { measuredHeightPx.toDp() },
        animationSpec = tween(DELETE_COLLAPSE_MS),
        label = "shelfCollapseHeight",
    )
    val collapseAlpha by animateFloatAsState(
        targetValue = if (collapsing) 0f else 1f,
        animationSpec = tween(200),
        label = "shelfCollapseAlpha",
    )
    val dismissState = rememberSwipeToDismissBoxState()
    var raised by remember { mutableStateOf(false) }
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart && !raised) {
            raised = true
            onSwiped()
        }
    }
    LaunchedEffect(pending, collapsing, raised) {
        if (raised && !pending && !collapsing) {
            // `raised` is this effect's own key: it falls only AFTER the card is back (or the reset was taken over by
            // the listener's next drag), never before, or the recomposition it causes would cancel the reset at its
            // first frame and leave the card swiped away (found on the emulator).
            try {
                dismissState.reset()
            } finally {
                raised = false
            }
        }
    }
    val error = MaterialTheme.colorScheme.error
    val glyph = rememberVectorPainter(Icons.Filled.Delete)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (collapsing) Modifier.height(collapseHeight).clipToBounds().alpha(collapseAlpha) else Modifier),
    ) {
        // Unbounded, so the card keeps its natural height while the frame above it shrinks.
        Box(
            modifier = Modifier
                .wrapContentHeight(Alignment.Top, unbounded = true)
                .onSizeChanged { if (!collapsing) measuredHeightPx = it.height },
        ) {
            SwipeToDismissBox(
                state = dismissState,
                enableDismissFromStartToEnd = false,
                enableDismissFromEndToStart = true,
                gesturesEnabled = live,
                backgroundContent = {
                    Box(
                        modifier = Modifier.fillMaxSize().drawBehind {
                            val revealed = -dismissState.requireOffset()
                            if (revealed <= 0f) return@drawBehind
                            val corner = CornerRadius(CardCorner.toPx())
                            val shape = Path().apply { addRoundRect(RoundRect(Rect(Offset.Zero, size), corner)) }
                            clipPath(shape) {
                                clipRect(left = (size.width - revealed).coerceAtLeast(0f)) {
                                    drawRect(error.copy(alpha = 0.2f))
                                    // 24dp glyph, 20dp from the trailing edge: the detail page's layer (20dp icon inset,
                                    // default 24dp icon), universal sentinels, not bucketed.
                                    val glyphPx = 24.dp.toPx()
                                    translate(left = size.width - 20.dp.toPx() - glyphPx, top = (size.height - glyphPx) / 2f) {
                                        with(glyph) { draw(size = Size(glyphPx, glyphPx), colorFilter = ColorFilter.tint(error)) }
                                    }
                                }
                            }
                        },
                    )
                },
            ) {
                content()
            }
        }
    }
}

/** The folder playlists' slot when their store cannot be read: one non-interactive line, never "no folder playlists". */
@Composable
private fun RootedUnreadableRow() {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.WarningAmber,
            contentDescription = null,
            tint = WarningAmber,
            modifier = Modifier.size(LocalVoxDimensions.current.glyphSm),
        )
        Text(
            text = RootedScrollTexts.STORE_UNREADABLE,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * A manual card's Play or Shuffle button. Not suspended: the real [IconButton], enabled as the caller
 * says (an empty playlist is disabled outside the mode too, and there the card tap opens the playlist).
 * [suspended] (the export selection mode): an inert 48dp box with the same icon in the same place and
 * the same dim, carrying NO pointer node, so a tap on it reaches the card's selection toggle; a disabled
 * [IconButton] would consume that tap (see `ManualPlaylistCard`'s role comment). The look is the same
 * because the [Icon]'s own `tint` decides its colour (the button's disabled content colour only feeds
 * LocalContentColor, which an explicit tint overrides; its container is transparent in both states) and
 * the button lays out a 40dp container inside a 48dp touch box with the icon centred (material3 1.4.0
 * `IconButtonImpl`, `smallContainerSize()` = 40dp), which the inert box mirrors.
 * The semantics keep the button's announcement: a disabled Button with the same label.
 */
@Composable
private fun CardActionButton(
    icon: ImageVector,
    contentDescription: String,
    iconSize: Dp,
    suspended: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (enabled) WarmWhiteAccent else DisabledDimWhite
    if (suspended) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    disabled()
                },
            contentAlignment = Alignment.Center,
        ) {
            // The inner 40dp box mirrors the real button's own layout (a 40dp container inside its 48dp
            // touch box), so the icon's pixel rounding follows the same path as the real button's.
            Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(iconSize))
            }
        }
    } else {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(iconSize))
        }
    }
}

/** An action chip of the MY PLAYLISTS header row (New · From Folder · Import · Export): an unselected VoxChip, labelSmall, its label dimmed and the chip inert when gated. */
@Composable
private fun HeaderRowChip(label: String, enabled: Boolean, onClick: () -> Unit) {
    VoxChip(
        selected = false,
        onClick = onClick,
        enabled = enabled,
        label = {
            Text(
                text = label,
                color = if (enabled) WarmWhiteAccent else DisabledDimWhite,
                style = MaterialTheme.typography.labelSmall,
            )
        },
    )
}

/** A text button of the export selection header's action slot (Export, Cancel): labelSmall, dimmed when disabled. */
@Composable
private fun HeaderRowButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled) {
        Text(
            text = label,
            color = if (enabled) WarmWhiteAccent else DisabledDimWhite,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

/**
 * Cycling album art thumbnail for playlist cards.
 *
 * Shows album art from the playlist's tracks, crossfading between them
 * every 2s in a shuffled order with staggered start. Falls back to a
 * dim placeholder when no art is available.
 */
@Composable
private fun CyclingPlaylistArt(artUris: List<String>, modifier: Modifier = Modifier) {
    if (artUris.isEmpty()) {
        VinylGroovePlaceholder(
            modifier = modifier,
            cornerRadius = 0f,
        )
        return
    }

    if (artUris.size == 1) {
        AsyncImage(
            model = artUris[0],
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
        return
    }

    // Shuffle once per composition — stable across recompositions
    val shuffled = remember(artUris) { artUris.distinct().shuffled() }
    // Stagger start offset so cards don't tick in unison
    val staggerMs = remember(artUris) { (0..1200L).random() }
    var currentIndex by remember(shuffled) { mutableIntStateOf(0) }

    LaunchedEffect(shuffled) {
        delay(staggerMs)
        while (true) {
            delay(2000)
            currentIndex = (currentIndex + 1) % shuffled.size
        }
    }

    Crossfade(
        targetState = currentIndex,
        animationSpec = tween(800),
        label = "playlistArt",
    ) { index ->
        AsyncImage(
            model = shuffled[index % shuffled.size],
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    }
}

// ---- Create Playlist Dialog ----

/** What the create dialog decides from the name typed so far (pure, so its rule is tested without a dialog). */
internal data class CreateNameVerdict(val trimmed: String, val isDuplicate: Boolean, val canCreate: Boolean)

/**
 * The live name rule of the create dialog (manual and folder playlist alike): a blank name cannot be created, a
 * name already taken ([existingNames], compared after trimming) is rejected as the listener types, and nothing
 * can be created while a submit is [inert]ly in flight.
 */
internal fun createNameVerdict(name: String, existingNames: Set<String>, inert: Boolean): CreateNameVerdict {
    val trimmed = name.trim()
    val isDuplicate = trimmed.isNotBlank() && trimmed in existingNames
    return CreateNameVerdict(trimmed, isDuplicate, canCreate = trimmed.isNotBlank() && !isDuplicate && !inert)
}

/**
 * The create-a-playlist dialog, the ONE shell (registry.D1) of the manual "New Playlist" and of the folder
 * playlist's "New Playlist From Folder": called with only its first three
 * parameters it is the manual dialog (see the note on the name, below).
 *
 * The folder variant adds a [title], its own [duplicateText], a default [initialName], [extraContent] (the
 * folder, the Include subfolders switch, the live count and the promise line; the text slot then scrolls, so
 * nothing is cut off beneath the keyboard), and the wait for a typed result: while [inert] every control is
 * disabled and the dialog does not close on its own; [confirmBusy] swaps the Create label for an indicator
 * (the caller raises it only when the wait is long); [errorText] is a typed refusal shown beneath the name,
 * cleared by [onNameEdited] when the listener types again.
 *
 * The name is the shell's own (saved with the dialog) UNLESS [controlledName] is given: then the caller owns it
 * (the folder playlist's create keeps its name in the hoisted `RootedFlowState`, so a host swap keeps what was
 * typed) and every edit goes to [onNameChange]. The manual dialog passes neither. Its
 * name (the shell's own) is `rememberSaveable`, which is
 * behaviour-neutral, because the manual dialog's `showCreateDialog` is not saved, so a recreated host never
 * recomposes the dialog to read a saved name.
 */
@Composable
internal fun CreatePlaylistDialog(
    existingNames: Set<String> = emptySet(),
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    title: String = "New Playlist",
    duplicateText: String = "A playlist with this name already exists",
    initialName: String = "",
    inert: Boolean = false,
    confirmBusy: Boolean = false,
    errorText: String? = null,
    onNameEdited: () -> Unit = {},
    controlledName: String? = null,
    onNameChange: (String) -> Unit = {},
    extraContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    var ownName by rememberSaveable { mutableStateOf(initialName) }
    val name = controlledName ?: ownName
    val verdict = createNameVerdict(name, existingNames, inert)
    val trimmed = verdict.trimmed
    val isDuplicate = verdict.isDuplicate
    val canCreate = verdict.canCreate
    val scroll = rememberScrollState()

    AlertDialog(
        onDismissRequest = { if (!inert) onDismiss() },
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(title) },
        text = {
            Column(modifier = if (extraContent != null) Modifier.verticalScroll(scroll) else Modifier) {
                TextField(
                    value = name,
                    onValueChange = {
                        if (controlledName != null) onNameChange(it) else ownName = it
                        onNameEdited()
                    },
                    enabled = !inert,
                    placeholder = { Text("Playlist name", color = LocalTextContrastColors.current.secondary) },
                    singleLine = true,
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = SoftWhite,
                        unfocusedTextColor = SoftWhite,
                        cursorColor = WarmWhiteAccent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = if (isDuplicate || errorText != null) MaterialTheme.colorScheme.error else WarmWhiteAccent,
                        unfocusedIndicatorColor = DimWhite.copy(alpha = 0.3f),
                    ),
                )
                if (isDuplicate) {
                    Text(
                        duplicateText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                } else if (errorText != null) {
                    Text(
                        errorText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                extraContent?.invoke(this)
            }
        },
        confirmButton = {
            TextButton(onClick = { if (canCreate) onConfirm(trimmed) },
                enabled = canCreate) {
                if (confirmBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = WarmWhiteAccent,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Create", color = if (canCreate) WarmWhiteAccent else DimWhite)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !inert) { Text("Cancel", color = DimWhite) }
        },
    )
}

// ---- Delete Playlist Dialog ----

@Composable
private fun DeletePlaylistDialog(
    playlistName: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    body: String = "Strike \"$playlistName\" from the register? This cannot be undone.",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Delete Playlist") },
        text = {
            Text(
                body,
                color = DimWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = DimWhite) }
        },
    )
}
