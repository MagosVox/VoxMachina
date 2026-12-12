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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.WarningAmber
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.sortSongsByAlbumThenTrack
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import com.voxmachinaaudio.player.ui.components.LazyVerticalScrollbarOverlay
import com.voxmachinaaudio.player.ui.components.lazyVerticalScrollbar
import com.voxmachinaaudio.player.ui.components.GhostSongItem
import com.voxmachinaaudio.player.ui.components.HeaderAccent
import com.voxmachinaaudio.player.ui.components.SongItem
import com.voxmachinaaudio.player.ui.components.VoxChip
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.DisabledDimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.voxSwitchColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberDebouncedMarqueeActive
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion

/**
 * Playlist sort modes.
 *
 * [MANUAL]: renders entries in the listener's authored insertion order (the order stored
 * in `Playlist.entries`, Resolved entries only). The curated insertion order
 * IS the recency signal for a manual playlist — the listener's last-added
 * track is at the tail — so a separate `RECENT` mode would add no information.
 * `Library`-wide `SortMode.RECENT` (driven by `recencyWitness` / DateAddedOnZero)
 * is unchanged and still applies to the global Library. MANUAL is the leftmost
 * chip and is the default sort for manual playlists; it is absent from
 * bit-perfect playlists (read-only, no listener-authored order). The chip the
 * listener last tapped is remembered app-wide and survives a restart; the page
 * opens on it where it offers it ([openingSortMode]).
 * Drag-handle reorder affordance is unlocked only
 * when this mode is active (`sh.calvin.reorderable`).
 *
 * `recencyWitness` is still used by the global Library
 * `SortMode.RECENT` branch (see `MusicRepository.sorted`).
 */
enum class PlaylistSortMode { MANUAL, TITLE, ARTIST, ALBUM, FOLDER }

/**
 * The sort chips a detail page offers. MANUAL only when the page has an authored/opening order
 * ([hasEntryOrder]); every other chip is always offered. A folder playlist shows
 * the same five as a manual playlist: MANUAL is the listener's order, FOLDER the live folder order.
 */
internal fun detailSortModes(hasEntryOrder: Boolean): List<PlaylistSortMode> =
    PlaylistSortMode.entries.filter { mode -> mode != PlaylistSortMode.MANUAL || hasEntryOrder }

/**
 * A stored chip name read back. Total: a null or unknown name is "never chosen" (null);
 * it is never written back.
 */
internal fun parsePlaylistSortMode(name: String?): PlaylistSortMode? =
    PlaylistSortMode.entries.firstOrNull { it.name == name }

/**
 * The chip a page opens on: the [remembered] chip when this page offers it
 * ([detailSortModes]), else the default: MANUAL where the page has an authored order ([hasEntryOrder]), TITLE
 * where it has none. A remembered chip the page cannot show is passed over, not changed.
 */
internal fun openingSortMode(remembered: PlaylistSortMode?, hasEntryOrder: Boolean): PlaylistSortMode =
    remembered?.takeIf { it in detailSortModes(hasEntryOrder) }
        ?: if (hasEntryOrder) PlaylistSortMode.MANUAL else PlaylistSortMode.TITLE

/**
 * The FOLDER chip's order for a folder playlist: [songs] by their place in
 * [folderOrder] (the view's live folder order, song ids), a song absent from it last. Stable.
 */
internal fun songsInFolderOrder(songs: List<Song>, folderOrder: List<Long>): List<Song> {
    val place = HashMap<Long, Int>(folderOrder.size * 2)
    folderOrder.forEachIndexed { i, id -> place.putIfAbsent(id, i) }
    return songs.sortedBy { place[it.id] ?: Int.MAX_VALUE }
}

/**
 * Detects the SETTLE edge of a drag: fed every change of the library's
 * drag state, or of the page's move counter, with the mirror's current key order, it answers the final order exactly
 * once, when a drag ends having netted a change, and null otherwise (a drag still going, no drag, or a drag that put
 * every row back). Generic over the key type [K] of the rows it watches: the detail
 * page's rows are song ids (`Long`), the Playlists tab's cards are playlist ids (`String`); the rule is one.
 *
 * The start is taken at the drag's first [onMove], before the mirror moves: the
 * drag state is read through a conflating `snapshotFlow`, so on a janky frame the first `true` it sees can arrive
 * after a move, and a start taken there would make a one-move drag net "no change" and be lost.
 */
internal class DragSettleTracker<K> {
    private var orderAtStart: List<K>? = null

    /**
     * Called BEFORE each move is applied; the first of a drag records where it began. [orderBeforeMove] is read
     * only then, so a long drag builds the id list once, not once per move.
     */
    fun onMove(orderBeforeMove: () -> List<K>) {
        if (orderAtStart == null) orderAtStart = orderBeforeMove()
    }

    fun onDragState(dragging: Boolean, currentOrder: List<K>): List<K>? {
        if (dragging) {
            if (orderAtStart == null) orderAtStart = currentOrder
            return null
        }
        val start = orderAtStart ?: return null
        orderAtStart = null
        return currentOrder.takeIf { it != start }
    }
}

/**
 * The actions of the unavailable-tracks menu in the count line, in order. "Remove all unavailable" is present
 * only when the screen has a removal handler ([canRemoveAll]): a folder playlist is read-only and a bit-perfect
 * playlist has no authored list, so a destructive offer that could act on nothing is absent, not dimmed.
 */
internal fun unavailableMenuActions(canRemoveAll: Boolean): List<String> =
    if (canRemoveAll) listOf(VIEW_UNAVAILABLE, REMOVE_ALL_UNAVAILABLE) else listOf(VIEW_UNAVAILABLE)

internal const val VIEW_UNAVAILABLE = "View unavailable"
internal const val REMOVE_ALL_UNAVAILABLE = "Remove all unavailable"

/** Display projection for ghost tracks in the playlist detail view. */
data class GhostDisplayInfo(
    val originalPath: String,
    val displayTitle: String,
    val displayArtist: String?,
    /** Non-null for auto-detected ghosts (Resolved entries whose song was deleted).
     *  Used by swipe-to-delete to call removeSong instead of removeGhostAt. */
    val resolvedSongId: Long? = null,
    /**
     * An explicit Ghost's position in the playlist's FULL `entries` list (not in the ghost list);
     * -1 for an auto-detected ghost, which is removed by song id.
     */
    val entryIndex: Int = -1,
    /**
     * The STORED Ghost this row shows, raw nullable fields intact — the `expected` of the
     * compare-and-remove at [entryIndex]. Never rebuilt from [displayTitle], which substitutes a
     * fallback for a null title. Null for an auto-detected ghost.
     */
    val storedGhost: PlaylistRepository.PlaylistEntry.Ghost? = null,
)

/**
 * One extra item of the detail screen's overflow menu: a folder playlist's
 * "Include subfolders" (a checkable item, [checked] non-null, drawn with a non-interactive switch beside the
 * label) and "Keep a copy as a playlist" (a plain item). A disabled item is drawn in the shared disabled dim.
 * The screen carries no listener-facing text of its own for these: [label] is the caller's.
 */
data class DetailOverflowItem(
    val label: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val checked: Boolean? = null,
)

/**
 * Shared playlist detail screen -- used for bit-perfect, manual and folder
 * playlists. The folder playlist's inputs are all additive and defaulted ([overflowItems], [onOrderSettled],
 * [reorderBusy], [folderOrder], [emptyText], [emptyActionLabel], [onEmptyAction], [statusNotice],
 * [onRenameAwaited]); the manual and bit-perfect call sites pass none of them. [initialSortMode] and [onSortChosen]
 * are passed by every production call site: the remembered chip and its tap.
 * Shows the track list with sort chips, Play All / Shuffle All.
 *
 * Ghost track rendering, the unavailable-tracks warning
 * (in the count line beneath the header: `N tracks · ⚠ M unavailable`),
 * (⋯) overflow menu with Rename / Clean Up Duplicates (Export lives on the Playlists tab).
 *
 * Swipe-to-delete on songs and ghost entries in manual playlists.
 * Bit-perfect playlist is read-only (populated by scanner).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistDetailScreen(
    playlistName: String,
    songs: List<Song>,
    ghostEntries: List<GhostDisplayInfo> = emptyList(),
    currentPlayingUri: String?,
    isBitPerfect: Boolean = false,
    deviceInfo: String? = null,
    // The folder playlist's rule line: one line that marquees when too long, and is never cut.
    // False keeps the BIT-PERFECT device line byte-identical.
    deviceInfoMarquee: Boolean = false,
    onSongTap: (Song, List<Song>) -> Unit,
    /**
     * Play All: receives the list the page is showing under its selected chip (the same list [onSongTap] receives),
     * so the queue starts in the order on screen.
     */
    onPlayAll: (List<Song>) -> Unit,
    onShuffleAll: () -> Unit,
    /**
     * Occurrence-scoped swipe-remove. Receives the
     * RESOLVED-TRACK INDEX of the swiped row (the exact authored occurrence in MANUAL, the
     * first matching entry in sorted modes) so removing one visible duplicate row does not
     * silently remove both. `null` disables swipe-to-remove (bit-perfect passes null).
     */
    onRemoveTrackAt: ((resolvedIdx: Int, songId: Long) -> Unit)? = null,
    /**
     * Removes the swiped Ghost row. The second argument is `onRefused`: the caller invokes it, on the
     * main thread, when nothing was removed (a stale index, a changed entry, an unbound repository),
     * so the row that already collapsed under the swipe is restored rather than reporting a removal
     * that did not happen. Never invoked on success; an auto-detected row (removed by song id) has no
     * refusal to report. `null` disables swipe-to-remove.
     */
    onRemoveGhost: ((ghost: GhostDisplayInfo, onRefused: () -> Unit) -> Unit)? = null,
    onRemoveAllGhosts: (() -> Unit)? = null,
    onNavigateToLibrary: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onRename: ((String) -> Unit)? = null,
    /**
     * Per-playlist Clean Up Duplicates entry.
     * Opens a preview dialog; the dialog calls back through
     * [onApplyCleanupDuplicates] only when the user explicitly taps Apply.
     */
    onShowCleanupPreview: (() -> Unit)? = null,
    existingPlaylistNames: Set<String> = emptySet(),
    /**
     * Listener-authored insertion order, Resolved entries only — drives the
     * MANUAL sort branch. `null` for bit-perfect
     * playlists (read-only, no authored order); when null the MANUAL chip is
     * filtered out of the chip row and the default sort falls to TITLE.
     */
    entryOrder: List<Long>? = null,
    /**
     * Drag-to-reorder commit callback. Receives
     * (fromResolvedIdx, toResolvedIdx) in resolved-track-list space (Ghosts
     * excluded; UI translates LazyColumn item indices via
     * [trackIndexFromListItemIndex] before invoking). `null` disables the
     * drag-handle affordance entirely; non-null + MANUAL sort + non-bit-perfect
     * + non-selection-mode unlocks the handle on each Track row.
     */
    onMoveTrack: ((Int, Int) -> Unit)? = null,
    /**
     * Multi-select bulk actions. Each receives
     * the currently-selected songId set as a `List<Long>`. `null` disables the
     * corresponding TextButton in [PlaylistSelectionHeader]. Bit-perfect path
     * wires the three non-destructive callbacks and passes `onRemoveSongs = null`
     * (read-only collection; Remove button absent on bit-perfect).
     */
    onPlaySelected: ((List<Long>) -> Unit)? = null,
    onPlayNextSelected: ((List<Long>) -> Unit)? = null,
    onAppendSelectedToQueue: ((List<Long>) -> Unit)? = null,
    onRemoveSongs: ((List<Long>) -> Unit)? = null,
    /**
     * True while the caller cannot yet tell a missing song from an unread library (D-RESTORED-GHOST-FLASH:
     * the first frames after a process-death restore, before the playlist store and the library table
     * have spoken). The screen then renders its header, and in the count line's own slot only blank
     * space of one text line: no "0 tracks", no warning, no empty-body text, no track rows, no Ghost rows
     * and no selection chrome, whatever [songs] and [ghostEntries] hold. A selection restored by
     * `rememberSaveable` is held untouched and returns at the first truth.
     *
     * What holds, and what does not: the body is blank, or holds only the rebuild cue when
     * [rebuildPending] is true, so nothing below the count line moves while pending. The name is the caller's: before the playlist store is read it is "" and fills in when the
     * playlist arrives. On the first truth a count line that gains the unavailable warning grows from one
     * text line to the 48dp touch floor, about 28dp, and the Play and Shuffle row and chips move down with
     * it; a line with no warning does not change height. Never true for BIT-PERFECT.
     */
    pending: Boolean = false,
    /**
     * A folder playlist's extra overflow items, in order, after Rename.
     * Empty for every other playlist.
     */
    overflowItems: List<DetailOverflowItem> = emptyList(),
    /**
     * A folder playlist's settled drag: fires ONCE per drag, at the settle
     * edge inside the drag-state collect and BEFORE the screen's own drag flag falls, with the mirror's final
     * song-id order. A drag that nets no change fires nothing. Non-null unlocks the drag handle exactly as
     * [onMoveTrack] does, but the write is the caller's, one per settled drag: no write happens mid-drag.
     * `null` (manual, bit-perfect) changes nothing.
     */
    onOrderSettled: ((List<Long>) -> Unit)? = null,
    /**
     * True while a folder playlist's reorder write is pending or would be refused: the drag
     * handles stay COMPOSED but inert, drawn dimmed in `DisabledDimWhite`, so no drag starts and no row shifts.
     * `false` (manual, bit-perfect) changes nothing.
     */
    reorderBusy: Boolean = false,
    /**
     * A folder playlist's live folder order, song ids: the FOLDER chip sorts by it instead of by path and
     * title. `null` (manual, bit-perfect) leaves the FOLDER chip as it was.
     */
    folderOrder: List<Long>? = null,
    /**
     * The chip the page opens on; `null` is the default (MANUAL when [entryOrder] is given, else TITLE). The
     * production routes pass the listener's remembered chip here; a chip this
     * page does not offer opens the default ([openingSortMode]). A screenshot preview names its chip the same
     * way. It seeds the selection at first composition and again whenever the `entryOrder == null` key changes;
     * between those, the listener's own taps own the selection.
     */
    initialSortMode: PlaylistSortMode? = null,
    /**
     * Fired on every sort chip tap, with the tapped chip, including a tap on the chip already shown (a page that
     * fell back to another chip still reports the listener's choice). The caller decides what to remember.
     * `null` remembers nothing.
     */
    onSortChosen: ((PlaylistSortMode) -> Unit)? = null,
    /**
     * A folder playlist's NoTracks body: when non-null the empty body is this
     * text, centred, under an amber warning glyph, instead of the manual playlist's line. [emptyActionLabel]
     * and [onEmptyAction] add one inline text button beneath it. `null` leaves the empty body unchanged.
     */
    emptyText: String? = null,
    emptyActionLabel: String? = null,
    onEmptyAction: (() -> Unit)? = null,
    /**
     * One status line under the title and its rule line (a folder playlist restored while its store cannot be
     * read, or whose rule has not arrived: the page is blank and says why). `null` adds nothing.
     */
    statusNotice: String? = null,
    /**
     * Members the caller can list but not reach (a folder playlist's tracks on an unreachable root, LR6, I11):
     * counted in the count line's unavailable warning and listed by "View unavailable", but NOT drawn as extra
     * rows, since the same tracks already stand in [songs]. Empty for every other playlist.
     */
    unavailableMembers: List<GhostDisplayInfo> = emptyList(),
    /**
     * Rename for a playlist whose rename must be awaited (a folder playlist, whose store answers with a typed
     * result): the dialog stays open, inert, until this returns. A non-null return is the inline refusal to
     * show beneath the name; `null` means the rename is finished (it succeeded, or the playlist is gone) and the
     * dialog closes. When non-null it takes the place of [onRename].
     */
    onRenameAwaited: (suspend (String) -> String?)? = null,
    /** The live duplicate-name line of the rename dialog. A folder playlist passes its own; the default is the manual playlist's. */
    renameDuplicateText: String = "A playlist with this name already exists",
    /**
     * True when [pending] is caused by a full rescan's rebuild window rather than by a cold restore or
     * the playlists store. Only while [pending] too: the body then shows the Library's own
     * [com.voxmachinaaudio.player.ui.components.CogitatingSigil] through the same 300 ms crossfade.
     * A cold restore and a playlists-store wait show nothing.
     */
    rebuildPending: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // Opening sort: the remembered chip where this page offers it, else MANUAL for a
    // page with an authored order (entryOrder != null) and TITLE for one without (bit-perfect). Resolved again
    // whenever the entryOrder == null key flips, against the page the screen has become.
    var sortMode by remember(entryOrder == null) {
        mutableStateOf(openingSortMode(initialSortMode, hasEntryOrder = entryOrder != null))
    }

    // Local sync-mirror of entryOrder for drag responsiveness.
    // sh.calvin.reorderable's onMove is non-suspending and expects synchronous
    // list mutation — but our reorder write goes through DataStore which is
    // async, producing a one-frame gap where the LazyColumn renders the OLD
    // order before the Flow re-emits. During that gap the library snaps the
    // dragged row back to its original slot, then animateItem fires the
    // row-changing animation when the Flow update arrives. Local
    // mutableStateListOf closes the gap: onMove mutates this synchronously
    // (drag is immediately visible at the new slot), the async VM call
    // follows, and when the Flow re-emits with the committed order, the
    // LaunchedEffect below verifies local matches and no-ops. Bidirectional
    // sync handles external mutations (song added/deleted from a different
    // surface) by resetting local from the new entryOrder.
    //
    // This is not a parallel mechanism: the drag
    // GESTURE is owned by the library; only the LIST PROJECTION mirrors
    // briefly for sync responsiveness. moveResolvedAtomic remains the sole
    // repo write path for resolved-index moves of a manual playlist's tracks
    // (the Playlists tab's card order has its own, reorderPlaylists); reorderEntries
    // is the residual batch full-list-replace alternative with no current
    // callers.
    // Monotonic, never-reused per-occurrence id source
    // for the MANUAL authored order. The remembered array survives recomposition AND
    // reconciliation rebuilds, so every mint is unique for the screen's lifetime — a stale
    // drag key therefore resolves to indexOfFirst → -1 (safe dropped move), never a recycled
    // id coincidentally matching a different occurrence (the failure mode a build-index
    // mapIndexed would have). Adapts QueueManager._nextEntryId (QueueManager.kt:54). Not
    // snapshot state: the counter drives no recomposition, it only mints ids.
    val entryIdCounter = remember { longArrayOf(0L) }
    fun mintEntryId(): Long = entryIdCounter[0]++
    val localEntryOrder = remember(entryOrder == null) {
        mutableStateListOf<ManualRow>().apply {
            entryOrder?.let { order -> addAll(order.map { id -> ManualRow(mintEntryId(), id) }) }
        }
    }
    // Gate the Flow→local reconciliation on active-drag state.
    // An ungated LaunchedEffect would overwrite
    // localEntryOrder whenever DataStore re-emitted
    // entryOrder — but on rapid drag, each of N per-onMove writes commits
    // and emits an INTERMEDIATE order that lags the locally-mutated-ahead
    // mirror. Without the gate, the LaunchedEffect blasts localEntryOrder
    // back to stale intermediate states mid-gesture, and the next onMove's
    // key-lookup operates against a scrambled mirror → tracks 2..9 jumble
    // on a 10→1 fast drag. The gate suppresses overwrites during a drag;
    // re-keying on isDragInProgress guarantees the LaunchedEffect re-fires
    // the moment the gesture settles (the manual page; a folder page also
    // keys on dragEnds, below). NOTE: if an intermediate DataStore
    // emit arrives in the Flow channel AFTER drag-settle but before the
    // final emit, the reconciliation will momentarily set localEntryOrder
    // to that intermediate order before the final emit corrects it (a
    // theoretically-perceptible single-frame flash on very rapid drags).
    // Self-correcting; no data integrity impact.
    var isDragInProgress by remember { mutableStateOf(false) }
    // A folder page counts each drag end the settle collect sees, so the
    // reconcile re-runs at every drag end even when the drag flag's rise and fall fell between two compositions
    // (the effect then sees no change in isDragInProgress). That is what puts a refused drag's rows back. A manual
    // page never counts one.
    var dragEnds by remember { mutableIntStateOf(0) }
    LaunchedEffect(entryOrder, isDragInProgress, dragEnds) {
        if (entryOrder != null && !isDragInProgress &&
            localEntryOrder.map { it.songId } != entryOrder
        ) {
            // Compare on the songId projection so an
            // internal reorder (already matching by songId) does NOT churn ids, while a
            // genuine external structural change DOES rebuild. Gated on !isDragInProgress so
            // ids are never reassigned under an active gesture.
            //
            // Reconcile by PRESERVING each surviving occurrence's entryId (match by
            // songId), minting fresh only for genuinely-new entries, never wholesale
            // re-minting every row. A wholesale re-mint churns every surviving row's Compose
            // key, which (a) pops unaffected rows instead of sliding them,
            // and (b) disposes an in-flight swipe-collapse composable, cancelling its pending
            // removal coroutine so a rapid second swipe is silently dropped.
            val reconciled = reconcileManualRows(localEntryOrder.toList(), entryOrder, ::mintEntryId)
            localEntryOrder.clear()
            localEntryOrder.addAll(reconciled)
        }
    }

    // Multi-select state. Mirrors
    // LibraryScreen.kt:264 byte-for-byte — rememberSaveable ArrayList<Long>
    // for rotation survival; derived Set + mutator. inSelectionMode is a pure
    // derived predicate, defined once below as `selectedIds.isNotEmpty() && !pending`.
    // BackHandler intercepts system-back gesture when in selection mode to exit
    // selection without navigating off-screen.
    var selectedIdsRaw by rememberSaveable { mutableStateOf(arrayListOf<Long>()) }
    val selectedIds = remember(selectedIdsRaw) { selectedIdsRaw.toSet() }
    fun setSelectedIds(newSet: Set<Long>) { selectedIdsRaw = ArrayList(newSet) }
    // inSelectionMode = a selection exists AND the page is not [pending] (D-RESTORED-GHOST-FLASH). While
    // pending the screen shows no selection chrome, and its Back handler, bulk-remove dialog and row taps
    // all treat the selection as absent. The saved selection is not touched (nothing clears it), so it
    // returns at the first truth, as ExportSelection.prune holds a restored export selection while the
    // playlists are not loaded.
    val inSelectionMode = selectedIds.isNotEmpty() && !pending
    BackHandler(enabled = inSelectionMode) { selectedIdsRaw = arrayListOf() }

    val collator = remember {
        java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
    }

    // Capture localEntryOrder content per recomposition for the remember key
    // (SnapshotStateList identity is stable; content snapshot drives invalidation).
    // The `toList()` allocation is one List<Long> per recomposition — negligible
    // for the typical ≤500-track playlist and tracked by Compose as a snapshot
    // read, so the MANUAL branch recomposes immediately when local mutates.
    val currentLocalOrder = localEntryOrder.toList()
    val orderedTracks = remember(songs, sortMode, currentLocalOrder, entryOrder, folderOrder) {
        when (sortMode) {
            PlaylistSortMode.TITLE -> sortedRowKeys(songs.sortedWith(compareBy(collator) { it.title }))
            PlaylistSortMode.ARTIST -> sortedRowKeys(songs.sortedWith(
                compareBy<Song> { it.artist == "<unknown>" }
                    .thenBy(collator) { it.artist }
                    .thenBy(collator) { it.title }))
            PlaylistSortMode.ALBUM -> sortedRowKeys(sortSongsByAlbumThenTrack(songs, collator))
            PlaylistSortMode.FOLDER -> sortedRowKeys(
                if (folderOrder != null) songsInFolderOrder(songs, folderOrder)
                else songs.sortedWith(
                    compareBy<Song, String>(collator) { it.folderPath }
                        .thenBy(collator) { it.title })
            )
            PlaylistSortMode.MANUAL -> {
                // Render the
                // listener's authored insertion order. Read from
                // currentLocalOrder (snapshot of localEntryOrder) so onMove
                // mutations are immediately visible without waiting for the
                // DataStore Flow round-trip — eliminates the snap-back-then-
                // animate visual.
                // Defensive empty fallback when entryOrder is null (bit-
                // perfect shouldn't reach MANUAL due to chip-row filter).
                //
                // Carry each occurrence's STABLE
                // ManualRow.entryId THROUGH the mapNotNull. mapNotNull can SHORTEN
                // the list (a deleted song drops out), so ids must travel with the
                // surviving rows — they cannot be re-zipped by position afterward.
                if (entryOrder == null) {
                    sortedRowKeys(songs)
                } else {
                    manualOrderedTracks(currentLocalOrder, songs)
                }
            }
        }
    }
    // Preserve the List<Song> `sorted` surface for existing consumers (track count,
    // select-all, onSongTap queue scope) — derived from orderedTracks, not recomputed
    // independently, so the two can never diverge.
    val sorted = remember(orderedTracks) { orderedTracks.map { it.song } }

    val listItems = remember(orderedTracks, sortMode, ghostEntries) {
        buildPlaylistItems(orderedTracks, sortMode, collator, ghostEntries)
    }
    // Each Ghost row's lazy key and state key (PlaylistGhostRows.kt) — derived from the same
    // ghostEntries as listItems, so a GhostTrack's ordinal indexes both.
    val ghostIdentities = remember(ghostEntries) { ghostRowIdentities(ghostEntries) }

    val isEmpty = songs.isEmpty() && ghostEntries.isEmpty()

    // Dialog state
    var showViewUnavailable by remember { mutableStateOf(false) }
    var showRemoveAllGhosts by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    // Bulk-Remove confirmation
    // dialog state. rememberSaveable for rotation survival.
    // The dialog renders when this flag is true AND selectedIds is non-empty
    // (defense — if selection somehow drains while dialog is open, no zero-
    // count "Remove 0 tracks" prompt appears).
    var showBulkRemoveDialog by rememberSaveable { mutableStateOf(false) }

    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxSize()) {
        // Hard-cut conditional swap
        // between the normal playlist header (VoxScreenHeader + device info +
        // track label + Play/Shuffle + sort chips) and PlaylistSelectionHeader
        // (selection-mode replacement; mirrors LibraryScreen.kt:513-557 swap
        // precedent — no AnimatedVisibility/Crossfade). When inSelectionMode is
        // true, the lux underline / device info / track count / Play+Shuffle /
        // sort chip row all disappear; the selection header replaces them in
        // place.
        if (inSelectionMode) {
            PlaylistSelectionHeader(
                selectedCount = selectedIds.size,
                totalCount = sorted.size,
                onSelectAll = { setSelectedIds(sorted.map { it.id }.toSet()) },
                onDeselectAll = { setSelectedIds(emptySet()) },
                onPlay = {
                    val ids = selectedIds.toList()
                    setSelectedIds(emptySet())
                    onPlaySelected?.invoke(ids)
                },
                onPlayNext = {
                    val ids = selectedIds.toList()
                    setSelectedIds(emptySet())
                    onPlayNextSelected?.invoke(ids)
                },
                onAppendToQueue = {
                    val ids = selectedIds.toList()
                    setSelectedIds(emptySet())
                    onAppendSelectedToQueue?.invoke(ids)
                },
                // Remove fires the bulk confirmation dialog rather than
                // immediately clearing+invoking. The dialog's
                // Confirm performs the clear-then-invoke; Cancel preserves
                // the selection so the listener can re-tap or refine.
                onRemoveSelected = if (onRemoveSongs != null) {
                    { showBulkRemoveDialog = true }
                } else null,
            )
        } else {
            // VoxScreenHeader with a trailingContent slot (registry.H13).
            // Symmetric clearance (registry.H8): 48dp on each side, for the back glyph and the trailing slot.
            // The back glyph is the component's Material default 48dp.
            // The trailing slot holds ONE 48dp control, the
            // OverflowMenu, which fits the header's 48dp end reservation; the unavailable-tracks
            // warning lives in the count line beneath: two 48dp controls overran the reservation
            // and landed the triangle on the title. BP fidelity tint via
            // HeaderAccent.Fidelity.
            Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            VoxScreenHeader(
                title = playlistName,
                onBack = onBack,
                accent = if (isBitPerfect) HeaderAccent.Fidelity else HeaderAccent.Neutral,
                trailingContent = if (!isBitPerfect && detailOverflowHasItems(
                        hasRename = onRename != null || onRenameAwaited != null,
                        hasCleanup = onShowCleanupPreview != null,
                        extraItems = overflowItems,
                    )
                ) {
                    {
                        OverflowMenuDropdown(
                            onRename = if (onRename != null || onRenameAwaited != null) {
                                { showRenameDialog = true }
                            } else null,
                            onCleanupDuplicates = onShowCleanupPreview,
                            extraItems = overflowItems,
                        )
                    }
                } else null,
            )

            if (deviceInfo != null) {
                Spacer(modifier = Modifier.height(2.dp))
                // registry.L3: under reduce-motion the line yields to the static wrapped form below, not to an
                // ellipsis, which would cut the path.
                if (deviceInfoMarquee && !rememberReduceMotion()) {
                    // The Box centres a line that fits; a longer one fills the width and marquees, as the
                    // Augury cards' titles do.
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(deviceInfo, style = MaterialTheme.typography.bodySmall, color = DimWhite,
                            maxLines = 1, modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE))
                    }
                } else {
                    Text(deviceInfo, style = MaterialTheme.typography.bodySmall, color = DimWhite,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
            if (statusNotice != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(statusNotice, style = MaterialTheme.typography.bodySmall, color = DimWhite,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
            Spacer(modifier = Modifier.height(4.dp))

            PlaylistDetailCountLine(
                trackCount = songs.size,
                ghostCount = ghostEntries.size + unavailableMembers.size,
                pending = pending,
                onViewUnavailable = { showViewUnavailable = true },
                onRemoveAllUnavailable = if (onRemoveAllGhosts != null) {
                    { showRemoveAllGhosts = true }
                } else null,
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Play / Shuffle -- centered, mirrors Library layout
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val canPlay = songs.isNotEmpty() && !pending
                IconButton(onClick = { onPlayAll(sorted) }, enabled = canPlay) {
                    Icon(Icons.Filled.PlayArrow, "Play All",
                        tint = if (canPlay) WarmWhiteAccent else DimWhite.copy(alpha = 0.3f))
                }
                IconButton(onClick = onShuffleAll, enabled = canPlay) {
                    Icon(Icons.Filled.Shuffle, "Shuffle All",
                        tint = if (canPlay) WarmWhiteAccent else DimWhite.copy(alpha = 0.3f))
                }
            }

            // Sort chips:
            // MANUAL leftmost (icon-only via Icons.AutoMirrored.Filled.Sort);
            // other chips remain text labels. MANUAL chip is filtered out for
            // bit-perfect playlists (read-only, no authored order — gated by
            // entryOrder == null).
            //
            // Spacing is a hardcoded 8.dp: `voxDims.spacerSm` would double the gap on
            // Large-class (16dp at TC44Grip / S24 Ultra), and Large is still phone size,
            // not a tablet posture. `registry.S2` token discipline yields the wrong visual
            // here, so 8dp is kept at all buckets as a knowing exception.
            //
            // Overflow strategy per registry.L1/L2: LazyRow (Filter chip row
            // zone canonical fallback). The five-chip row is about 314dp
            // wide at fontScale 1.0 (hand-figure) against 280dp available at
            // Compact 320dp, so it
            // clips below about 354dp and its last chip is partly off-screen
            // at rest there. The scroll is kept, and the clip is a recorded
            // exception to the cut-off law (registry L2 exception). Where
            // the row fits, the LazyRow is visually identical to a plain Row.
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(detailSortModes(hasEntryOrder = entryOrder != null)) { mode ->
                    VoxChip(
                        selected = sortMode == mode,
                        onClick = {
                            sortMode = mode
                            onSortChosen?.invoke(mode)
                        },
                        label = {
                            when (mode) {
                                PlaylistSortMode.MANUAL -> Icon(
                                    // Icons.AutoMirrored.Filled.Sort — RTL-correct
                                    // (the non-mirrored Icons.Filled.Sort is
                                    // deprecated in favor of this variant).
                                    Icons.AutoMirrored.Filled.Sort,
                                    contentDescription = "Manual order",
                                    tint = if (sortMode == mode) WarmWhiteAccent else DimWhite,
                                    modifier = Modifier.size(18.dp),
                                )
                                PlaylistSortMode.FOLDER -> Text(
                                    text = "Folder",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                else -> Text(
                                    text = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        },
                    )
                }
            }
        }
        }

        if (pending) {
            // Render nothing, then compose on the first truth (the AuguryShelfState.Loading idiom): an
            // empty list here is the seed, not the listener's playlist. While the cause is a library
            // rebuild (D-PENDING-CUE) the Library tab's cogitating sigil stands in the body, exactly as
            // LibraryScreen composes it, through the same 300 ms crossfade; a cold restore shows nothing.
            Crossfade(
                targetState = rebuildPending,
                animationSpec = tween(durationMillis = 300),
                label = "playlist-pending-cogitating-sigil-crossfade",
            ) { rebuilding ->
                if (rebuilding) {
                    com.voxmachinaaudio.player.ui.components.CogitatingSigil(
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        } else if (isEmpty) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (emptyText != null) {
                        // A folder playlist's NoTracks body: the amber warning glyph (the registered empty-state
                        // hero size) over centred, padded text, so a long line never runs to the screen edge.
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = WarningAmber,
                            modifier = Modifier.size(voxDims.glyphLg),
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            emptyText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = DimWhite,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
                        )
                        if (emptyActionLabel != null && onEmptyAction != null) {
                            Spacer(modifier = Modifier.height(12.dp))
                            TextButton(onClick = onEmptyAction) {
                                Text(emptyActionLabel, color = WarmWhiteAccent)
                            }
                        }
                    } else {
                    Text(
                        if (isBitPerfect) "No signal achieves purity on this device."
                        else "The manifest is bare. Inscribe your selections.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = DimWhite,
                    )
                    }
                    if (!isBitPerfect && emptyText == null && onNavigateToLibrary != null) {
                        Spacer(modifier = Modifier.height(12.dp))
                        TextButton(onClick = onNavigateToLibrary) {
                            Text("Add from Library", color = WarmWhiteAccent)
                        }
                    }
                }
            }
        } else {
            val playlistListState = rememberLazyListState()
            // Suspend per-row title marquees while the playlist
            // list is flung AND for a settle window after it stops, so re-arming the marquee
            // never collides with the stretch-overscroll recede and freezes it (the
            // tap-decouple defect — see rememberDebouncedMarqueeActive / registry.T2b).
            val playlistMarqueeActive = rememberDebouncedMarqueeActive(playlistListState)

            // Build letter index for sidebar -- keyed on title in sorted order
            val sidebarApplicable = sortMode in setOf(
                PlaylistSortMode.TITLE, PlaylistSortMode.ARTIST, PlaylistSortMode.ALBUM,
            )
            val letterIndexMap = remember(listItems, sortMode) {
                if (!sidebarApplicable) return@remember emptyMap()
                val map = mutableMapOf<Char, Int>()
                for ((index, item) in listItems.withIndex()) {
                    val text = when (item) {
                        is PlaylistItem.Header -> item.text
                        is PlaylistItem.Track -> when (sortMode) {
                            PlaylistSortMode.TITLE -> item.song.title
                            PlaylistSortMode.ARTIST -> item.song.artist
                            PlaylistSortMode.ALBUM -> item.song.album
                            else -> null
                        }
                        is PlaylistItem.GhostTrack -> null
                    }
                    val ch = text?.firstOrNull()?.uppercaseChar() ?: continue
                    val letter = if (ch.isLetter()) ch else '#'
                    if (letter !in map) map[letter] = index
                }
                map
            }

            Box(modifier = Modifier.fillMaxSize()) {
                // Settle edge for a folder playlist's drag. Declared before the reorder state so its onMove can feed it.
                // moveTick joins the drag state in the settle collect below: a drag whose `true` and `false` fall in
                // one conflated snapshot still changes the tick, so its end is seen. Not keyed on the
                // reorder state: a start is cleared only by the drag's end, so it must outlive a rebuilt state.
                val settleTracker = remember { DragSettleTracker<Long>() }
                var moveTick by remember { mutableIntStateOf(0) }
                val currentOnOrderSettled by rememberUpdatedState(onOrderSettled)
                // Reorder library wiring.
                // sh.calvin.reorderable.rememberReorderableLazyListState wraps the
                // existing playlistListState. onMove receives from/to LazyColumn
                // item indices; translate to resolved-track-list indices via
                // trackIndexFromListItemIndex (Ghost-skipping), then dispatch
                // through onMoveTrack. Both endpoints must translate to non-null
                // Track indices — if either is on a Header or GhostTrack row, no
                // dispatch (defense-in-depth; only Track rows are wrapped in
                // ReorderableItem so the library cannot trigger a drag from
                // Headers/Ghosts by construction).
                val reorderableState = rememberReorderableLazyListState(playlistListState) { from, to ->
                    // Fast-drag: resolve from/to via STABLE
                    // KEYS, not LazyListItemInfo.index. The reorderable library
                    // re-reads positions from LazyListState.layoutInfo on each
                    // gesture frame; on rapid drag, multiple onMove callbacks
                    // fire within a single frame BEFORE LazyColumn recomposes
                    // with the mutated localEntryOrder, so from.index/to.index
                    // still reference the pre-mutation slots. Using
                    // from.index as an index into localEntryOrder evicts the
                    // wrong element → tracks 2..9 scramble on a 10→1 fast
                    // drag. localEntryOrder is mutated synchronously below and
                    // is the single source of truth; key lookup against it
                    // returns the dragged item's actual current position
                    // regardless of layoutInfo recomposition lag.
                    val fromKey = from.key as? Long ?: return@rememberReorderableLazyListState
                    val toKey = to.key as? Long
                    // Resolve by stable entryId, not by
                    // value. indexOf(songId) would return the FIRST copy, so dragging the
                    // 2nd of a duplicated song would silently move the 1st. A stale/rebuilt key
                    // finds no match → resolveReorderTargets returns null and the move is
                    // dropped (safe, never a wrong-row move). Extracted for unit test.
                    val (fromTrack, toTrack) = resolveReorderTargets(
                        localEntryOrder, fromKey, toKey, listItems, to.index,
                    ) ?: return@rememberReorderableLazyListState
                    // Mutate localEntryOrder SYNCHRONOUSLY so the LazyColumn next-frame
                    // renders with the new order — the library's drag-visual reconciliation
                    // sees the row in its NEW slot, no snap-back. The async VM call below
                    // persists via moveResolvedAtomic; DataStore single-actor mutex serializes
                    // the per-onMove writes in submission order.
                    // On a folder page a drag begins at its first move (E-3a): the settle start is taken here,
                    // before the mirror moves, and the reconcile is held off from here, even before the collect
                    // sees `true`. Its end is counted in the collect (dragEnds). A manual page passes no settle
                    // callback, so none of this runs for it.
                    if (currentOnOrderSettled != null) {
                        settleTracker.onMove { localEntryOrder.map { it.songId } }
                        isDragInProgress = true
                        moveTick++
                    }
                    val moved = localEntryOrder.removeAt(fromTrack)
                    localEntryOrder.add(toTrack, moved)
                    onMoveTrack?.invoke(fromTrack, toTrack)
                }
                // Drive isDragInProgress from the library's drag-state. Observed
                // via snapshotFlow so the parent-scope LaunchedEffect(entryOrder,
                // isDragInProgress, dragEnds) re-fires the moment the drag settles and
                // reconciles localEntryOrder with the final committed entryOrder.
                //
                // The SETTLE edge is read here, in the same collect, and
                // [onOrderSettled] fires BEFORE isDragInProgress falls. A caller that records the settled order
                // in that call has already changed entryOrder when the reconcile effect next runs, so the rows
                // are never pulled back to the stale order (no snap-back). Each drag end is counted
                // (dragEnds) after the settle, so the reconcile re-runs even when no composition saw the drag
                // flag rise: a refused drag's rows go back. A manual page passes no callback: the collect then
                // only tracks the drag flag (its moveTick and dragEnds never change).
                LaunchedEffect(reorderableState) {
                    snapshotFlow { reorderableState.isAnyItemDragging to moveTick }
                        .collect { (dragging, _) ->
                            // No settle callback (manual, bit-perfect): no id list is built.
                            currentOnOrderSettled?.let { onSettled ->
                                settleTracker.onDragState(dragging, localEntryOrder.map { it.songId })?.let(onSettled)
                                if (!dragging) dragEnds++
                            }
                            isDragInProgress = dragging
                        }
                }
                val handleEnabled = sortMode == PlaylistSortMode.MANUAL &&
                    !isBitPerfect &&
                    (onMoveTrack != null || onOrderSettled != null) &&
                    !inSelectionMode

                // Scrub-state hoisted
                // here, shared between (a) the .lazyVerticalScrollbar modifier
                // on the LazyColumn (reads for thumb-alpha switch 0.50→0.70 on
                // grab) and (b) the sibling LazyVerticalScrollbarOverlay (writes
                // on drag start/end via try/finally; owns the pointerInput chain
                // + scrollToItem dispatch). The two are MANUAL-mode-only because
                // the alphabet sidebar owns the right edge in TITLE/ARTIST/ALBUM
                // modes; sort-mode-mutex enforced at composition time, NOT at
                // gesture time.
                val isManualMode = sortMode == PlaylistSortMode.MANUAL
                val scrollbarGrabState = remember { mutableStateOf(false) }

                LazyColumn(
                    state = playlistListState,
                    contentPadding = PaddingValues(
                        // end-padding decomposes per surface:
                        //   sidebar branch: 24.dp, as in the FastScrollSidebar.
                        //   MANUAL branch: 14.dp = barWidth(4) + rightInset(4) + clearance(6).
                        //     The 8dp portion is the geometric inevitability of the
                        //     scrollbar's footprint at [size.width - 8dp, size.width - 4dp].
                        //     The 6dp clearance is a UNIVERSAL sub-bucket sentinel —
                        //     explicitly NOT bucketed via voxDims.spacerXs because the
                        //     thing being cleared (a 4dp universal ornament) is itself
                        //     not bucketed. 6dp is the smallest justified breath from
                        //     a hairline ornament across all VoxScreenClass buckets.
                        end = when {
                            sidebarApplicable && songs.size >= 50 -> 24.dp
                            isManualMode -> 14.dp
                            else -> 0.dp
                        },
                    ),
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (isManualMode) Modifier.lazyVerticalScrollbar(
                                state = playlistListState,
                                grabState = scrollbarGrabState,
                            ) else Modifier
                        ),
                ) {
                    items(
                        items = listItems,
                        key = { item ->
                            when (item) {
                                is PlaylistItem.Header -> "header_${item.text}"
                                is PlaylistItem.Track -> item.rowKey
                                // Content-keyed, not the ordinal in the ghost list: removing one Ghost
                                // must not hand its key to the next row (ghostRowIdentities).
                                is PlaylistItem.GhostTrack -> ghostIdentities[item.index].lazyKey
                            }
                        },
                    ) { item ->
                        when (item) {
                            is PlaylistItem.Header -> {
                                // Header renders OUTSIDE ReorderableItem — not draggable;
                                // animateItem applied directly to the section header so it
                                // animates alongside Track and GhostTrack rows during
                                // reorder operations.
                                PlaylistSectionHeader(
                                    text = item.text,
                                    isBitPerfect = isBitPerfect,
                                    modifier = Modifier.animateItem(),
                                )
                            }
                            is PlaylistItem.Track -> {
                                val song = item.song
                                // Queue scope is the WHOLE playlist in current sort order, NOT the
                                // sort-bucket subset. Playlists are containers; sort is a view.
                                // ArtistDetail/AlbumDetail at MainActivity.kt
                                // keep their drill-down scoping — those routes ARE the category.
                                // ReorderableItem wraps each Track row. sh.calvin.reorderable
                                // applies Modifier.animateItem AUTOMATICALLY per its own
                                // README contract — explicit animateItem here would double-
                                // animate (library translates the dragged row via drag-offset
                                // AND Compose animates the slot transition), producing the
                                // snap-back-then-animate visual.
                                // smoke. Header and GhostTrack rows (rendered OUTSIDE
                                // ReorderableItem) still need explicit Modifier.animateItem.
                                ReorderableItem(
                                    state = reorderableState,
                                    key = item.rowKey,
                                ) { isDragging ->
                                    // Drag-lift visual: WarmWhiteAccent 0.15f alpha tint
                                    // on the entire wrapping Row (handle + SwipeToDismiss
                                    // content). Differential against SongItem's existing
                                    // tints (selection 0.12f, playing 0.08f) — binary-data-
                                    // effect aesthetic.
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = if (isDragging) {
                                            Modifier.background(WarmWhiteAccent.copy(alpha = 0.15f))
                                        } else Modifier,
                                    ) {
                                        if (handleEnabled) {
                                            // Drag handle — 48dp IconButton (touch-target
                                            // floor per Geometric Canon II.5) with 24dp
                                            // DragHandle icon at DimWhite (recessive
                                            // affordance — registry.C1 token semantics).
                                            // Modifier order: size THEN draggableHandle
                                            // per sh.calvin.reorderable example pattern.
                                            IconButton(
                                                onClick = {},
                                                modifier = Modifier
                                                    .size(48.dp)
                                                    // Composed but inert while a folder playlist's write is
                                                    // pending or would be refused (I15, F12): never removed,
                                                    // so no row shifts. Drawn dimmed on the house's disabled
                                                    // icon tint (Color.kt DisabledDimWhite, as the Augury
                                                    // card's disabled glyphs).
                                                    .draggableHandle(enabled = !reorderBusy),
                                            ) {
                                                Icon(
                                                    Icons.Filled.DragHandle,
                                                    contentDescription = "Drag to reorder",
                                                    tint = if (reorderBusy) DisabledDimWhite else DimWhite,
                                                    modifier = Modifier.size(24.dp),
                                                )
                                            }
                                        }
                                        // Selection wiring: onClick
                                        // toggles selection in selection mode, else dispatches
                                        // play. onLongClick always toggles (enters selection
                                        // mode from outside; extends from inside — mirrors
                                        // LibraryScreen.kt:683-708 SongItem pattern).
                                        // isSelected drives SongItem's selection-tint at 0.12f.
                                        val rowOnClick: () -> Unit = if (inSelectionMode) {
                                            {
                                                setSelectedIds(
                                                    if (song.id in selectedIds) selectedIds - song.id
                                                    else selectedIds + song.id
                                                )
                                            }
                                        } else {
                                            { onSongTap(song, sorted) }
                                        }
                                        val rowOnLongClick: () -> Unit = {
                                            setSelectedIds(
                                                if (song.id in selectedIds) selectedIds - song.id
                                                else selectedIds + song.id
                                            )
                                        }
                                        if (onRemoveTrackAt != null) {
                                            SwipeToDismissSongItem(
                                                song = song,
                                                isPlaying = song.uri == currentPlayingUri,
                                                onClick = rowOnClick,
                                                onRemove = {
                                                    val resolvedIdx = resolveSwipeTargetIndex(
                                                        isManual = sortMode == PlaylistSortMode.MANUAL,
                                                        order = localEntryOrder,
                                                        rowKey = item.rowKey,
                                                        songId = item.song.id,
                                                        entryOrder = entryOrder,
                                                    )
                                                    // Pass the songId so the repository can identity-guard
                                                    // the positional delete against a concurrent external
                                                    // write (never remove a different entry than swiped).
                                                    if (resolvedIdx >= 0) onRemoveTrackAt(resolvedIdx, item.song.id)
                                                },
                                                formatTag = if (isBitPerfect) buildFormatTag(song) else null,
                                                enabled = !inSelectionMode,
                                                isSelected = song.id in selectedIds,
                                                onLongClick = rowOnLongClick,
                                                marqueeActive = playlistMarqueeActive,
                                            )
                                        } else {
                                            SongItem(
                                                song = song,
                                                isPlaying = song.uri == currentPlayingUri,
                                                isSelected = song.id in selectedIds,
                                                onClick = rowOnClick,
                                                onLongClick = rowOnLongClick,
                                                formatTag = if (isBitPerfect) buildFormatTag(song) else null,
                                                marqueeActive = playlistMarqueeActive,
                                            )
                                        }
                                    }
                                }
                            }
                            is PlaylistItem.GhostTrack -> {
                                // Ghost rows render OUTSIDE ReorderableItem — not
                                // draggable. animateItem applied directly.
                                if (onRemoveGhost != null) {
                                    // The row's swipe, dialog and collapse state is keyed on the row AND
                                    // its list (GhostRowStateKey): equal Ghosts shift position when one is
                                    // removed, and an unkeyed state would hand the removed row's collapsed
                                    // height to its neighbour.
                                    key(ghostIdentities[item.index].stateKey) {
                                        SwipeToDismissGhostItem(
                                            ghost = item.ghost,
                                            onRemove = { onRefused -> onRemoveGhost(item.ghost, onRefused) },
                                            // Disable swipe in selection mode.
                                            // onLongClick = {} — ghosts have no songId
                                            // and cannot enter selection mode.
                                            enabled = !inSelectionMode,
                                            onLongClick = {},
                                            modifier = Modifier.animateItem(),
                                        )
                                    }
                                } else {
                                    GhostSongItem(
                                        displayTitle = item.ghost.displayTitle,
                                        displayArtist = item.ghost.displayArtist,
                                        modifier = Modifier.animateItem(),
                                    )
                                }
                            }
                        }
                    }
                }

                if (sidebarApplicable && songs.size >= 50) {
                    FastScrollSidebar(
                        letterIndexMap = letterIndexMap,
                        listState = playlistListState,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }

                // Sibling overlay: 48dp-wide
                // invisible gesture-handling Box at Alignment.CenterEnd. Owns
                // the pointerInput chain (awaitEachGesture + verticalDrag),
                // dispatches state.scrollToItem(targetItem, withinItem) per
                // absolute-position mapping, manages scrollbarGrabState via
                // try/finally. Conditionally composed only in MANUAL mode —
                // mutex with FastScrollSidebar above. Removing the overlay
                // from composition on sort-mode flip cancels any in-flight
                // gesture coroutine via Compose's pointer-input lifecycle.
                if (isManualMode) {
                    LazyVerticalScrollbarOverlay(
                        state = playlistListState,
                        isGrabbing = scrollbarGrabState,
                    )
                }
            }
        }
    }

    // ---- Dialogs ----

    if (showViewUnavailable) {
        ViewUnavailableDialog(
            ghosts = ghostEntries + unavailableMembers,
            onDismiss = { showViewUnavailable = false },
        )
    }

    if (showRemoveAllGhosts && onRemoveAllGhosts != null) {
        RemoveAllGhostsDialog(
            ghostCount = ghostEntries.size,
            onConfirm = {
                onRemoveAllGhosts()
                showRemoveAllGhosts = false
            },
            onDismiss = { showRemoveAllGhosts = false },
        )
    }

    // Bulk-Remove confirmation dialog. Fires
    // from PlaylistSelectionHeader Remove tap. inSelectionMode guard prevents
    // a zero-count "Remove 0 tracks" prompt if selection drains mid-render.
    if (showBulkRemoveDialog && inSelectionMode && onRemoveSongs != null) {
        RemoveTracksConfirmDialog(
            singleTrackTitle = null,
            bulkCount = selectedIds.size,
            onConfirm = {
                showBulkRemoveDialog = false
                val ids = selectedIds.toList()
                setSelectedIds(emptySet())
                onRemoveSongs.invoke(ids)
            },
            onDismiss = { showBulkRemoveDialog = false },
        )
    }

    if (showRenameDialog && onRenameAwaited != null) {
        RenamePlaylistDialog(
            currentName = playlistName,
            existingNames = existingPlaylistNames,
            onConfirm = {},
            onDismiss = { showRenameDialog = false },
            duplicateText = renameDuplicateText,
            awaited = onRenameAwaited,
            onFinished = { showRenameDialog = false },
        )
    } else if (showRenameDialog && onRename != null) {
        RenamePlaylistDialog(
            currentName = playlistName,
            existingNames = existingPlaylistNames,
            onConfirm = { newName ->
                onRename(newName)
                showRenameDialog = false
            },
            onDismiss = { showRenameDialog = false },
            duplicateText = renameDuplicateText,
        )
    }
}

// ---- Count line with the inline unavailable-tracks warning ----

/**
 * The centred count line beneath the header: `N tracks`, and — when [ghostCount] is non-zero —
 * `  ·  ⚠ M unavailable`, the warning group being one tappable button that opens the
 * "View unavailable" / "Remove all unavailable" actions (it is not in the header's trailing slot,
 * where it would overrun the 48dp end reservation).
 * "Remove all unavailable" is present only when [onRemoveAllUnavailable] is non-null (a read-only
 * folder playlist offers only "View unavailable").
 *
 * The glyph is `Icons.Outlined.WarningAmber` in [WarningAmber], matching the Engine's warning-glyph
 * convention (`ErrorRow`, `ServerStatusRow`); the count text keeps `bodyMedium` / [DimWhite] so the
 * line reads as one sentence and the amber glyph alone carries the alarm. The group is a single
 * Button-role node described as "M unavailable tracks"; its 48dp touch floor (geometric.II.5) is
 * `minimumInteractiveComponentSize()`, which makes the line 48dp tall only when ghosts exist.
 *
 * While [pending] (the library or the playlist store not yet read) the line states nothing: it holds
 * one text line of height with a blank ([PENDING_BLANK], hidden from accessibility). That is the height
 * of a line with no warning; a line that gains the warning on the first truth grows from it to the 48dp
 * touch floor (about 28dp), so the slot is held for the common case, not for every case.
 */
@Composable
internal fun PlaylistDetailCountLine(
    trackCount: Int,
    ghostCount: Int,
    onViewUnavailable: () -> Unit,
    onRemoveAllUnavailable: (() -> Unit)?,
    modifier: Modifier = Modifier,
    pending: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val style = MaterialTheme.typography.bodyMedium
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (pending) {
            // A no-break space: one line of the same style, so the slot keeps its height.
            Text(PENDING_BLANK, style = style, color = DimWhite, modifier = Modifier.clearAndSetSemantics {})
            return@Row
        }
        Text("$trackCount track${if (trackCount != 1) "s" else ""}", style = style, color = DimWhite)
        if (ghostCount > 0) {
            // Decorative separator: the group beside it carries the semantics.
            Text("  ·  ", style = style, color = DimWhite, modifier = Modifier.clearAndSetSemantics {})
            // Inside the branch: the menu's open state does not outlive the ghosts, so it cannot reopen
            // by itself when unavailable tracks return.
            var expanded by remember { mutableStateOf(false) }
            Box {
                Row(
                    modifier = Modifier
                        .clickable(role = Role.Button) { expanded = true }
                        .minimumInteractiveComponentSize()
                        .semantics { contentDescription = "$ghostCount unavailable ${if (ghostCount != 1) "tracks" else "track"}" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null, // the group's contentDescription is the label
                        tint = WarningAmber,
                        modifier = Modifier.size(voxDims.glyphSm),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("$ghostCount unavailable", style = style, color = DimWhite, modifier = Modifier.clearAndSetSemantics {})
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier
                        .background(MatteBlack, RoundedCornerShape(4.dp))
                        .auramiteBorderSmall(),
                ) {
                    // The actions come from unavailableMenuActions: "Remove all unavailable" is absent, not dimmed, when
                    // the screen has no removal handler (a folder playlist is read-only; a bit-perfect playlist has
                    // no authored list): a destructive offer that can act on nothing.
                    unavailableMenuActions(canRemoveAll = onRemoveAllUnavailable != null).forEach { action ->
                        DropdownMenuItem(
                            text = { Text(action, color = SoftWhite) },
                            onClick = {
                                expanded = false
                                if (action == VIEW_UNAVAILABLE) onViewUnavailable() else onRemoveAllUnavailable?.invoke()
                            },
                        )
                    }
                }
            }
        }
    }
}

// ---- Overflow (⋯) dropdown ----

/**
 * True when the detail's overflow menu would hold at least one item. A page that offers nothing (a folder
 * playlist that is Pending with no rule yet, or whose store cannot be read) shows no menu button at all, never a
 * button that opens an empty menu.
 */
internal fun detailOverflowHasItems(hasRename: Boolean, hasCleanup: Boolean, extraItems: List<DetailOverflowItem>): Boolean =
    hasRename || hasCleanup || extraItems.isNotEmpty()

@Composable
private fun OverflowMenuDropdown(
    onRename: (() -> Unit)?,
    onCleanupDuplicates: (() -> Unit)? = null,
    extraItems: List<DetailOverflowItem> = emptyList(),
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        // No .size(32.dp) here:
        // it is below the 48dp touch-target floor (geometric.II.5, registry.B2). Material default
        // 48dp touch target preserved; inner Icon visual size 20.dp retained as sub-bucket sentinel.
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, "Menu", tint = DimWhite, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .background(MatteBlack, RoundedCornerShape(4.dp))
                .auramiteBorderSmall(),
        ) {
            if (onRename != null) {
                DropdownMenuItem(
                    text = { Text("Rename", color = SoftWhite) },
                    onClick = { expanded = false; onRename() },
                )
            }
            extraItems.forEach { item ->
                DropdownMenuItem(
                    text = { Text(item.label, color = if (item.enabled) SoftWhite else DisabledDimWhite) },
                    onClick = { expanded = false; item.onClick() },
                    enabled = item.enabled,
                    trailingIcon = item.checked?.let { checked ->
                        {
                            // Decorative: the item itself is the control (the same switch, in the same colours, as
                            // the create dialog's row).
                            Switch(checked = checked, onCheckedChange = null, enabled = item.enabled, colors = voxSwitchColors())
                        }
                    },
                )
            }
            if (onCleanupDuplicates != null) {
                DropdownMenuItem(
                    text = { Text("Clean Up Duplicates", color = SoftWhite) },
                    onClick = { expanded = false; onCleanupDuplicates() },
                )
            }
        }
    }
}

// Structural scaffold mirror of LibraryScreen.SelectionHeader at :2146-2211
// with the 4th slot replaced (Add to Playlist → Remove from Playlist; the
// 4th button is conditional on onRemoveSelected != null, so bit-perfect
// playlists get a 3-action header).
//
// Layout per LibraryScreen precedent: outer Column with horizontalPadding +
// vertical 8.dp; top Row(SpaceBetween) "N selected" + Select All/Deselect All;
// bottom Row(spacedBy(4.dp, CenterHorizontally)) of action TextButtons with
// PaddingValues(6.dp, 2.dp) contentPadding and labelSmall typography. All
// labels WarmWhiteAccent (Library parity over
// colorScheme.error). The spacedBy(4.dp) is registry.S2 drift
// inherited from LibraryScreen.SelectionHeader:1824; the drift
// inventory already covers that site, and this mirror does not
// escalate it.

@Composable
private fun PlaylistSelectionHeader(
    selectedCount: Int,
    totalCount: Int,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    onPlay: () -> Unit,
    onPlayNext: () -> Unit,
    onAppendToQueue: () -> Unit,
    onRemoveSelected: (() -> Unit)? = null,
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
            TextButton(onClick = onPlay, contentPadding = actionContentPadding) {
                Text("Play", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onPlayNext, contentPadding = actionContentPadding) {
                Text("Play Next", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onAppendToQueue, contentPadding = actionContentPadding) {
                Text("Add to Queue", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
            if (onRemoveSelected != null) {
                // Label is "Remove" rather than "Remove from Playlist":
                // the 4-button
                // action row on Compact 320dp fits with ~49dp slack using "Remove"
                // (~53dp chip); the longer label "Remove from Playlist" (~95dp chip)
                // narrows the slack to ~7dp at fontScale 1.0 — too tight against
                // sp scaling. "Remove" also mirrors the RemoveAllGhostsDialog
                // confirm button precedent at the confirmation dialog.
                TextButton(onClick = onRemoveSelected, contentPadding = actionContentPadding) {
                    Text("Remove", color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

// ---- Swipe-to-dismiss wrappers (dual-mode) ----
// When `enabled = false` (selection mode active), wrappers bypass
// SwipeToDismissBox entirely and render the inner SongItem/GhostSongItem
// directly. The `onLongClick` parameter is threaded through to SongItem's
// long-press slot to enable selection-mode entry from swipe-dismissible rows.

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeToDismissSongItem(
    song: Song,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    formatTag: String? = null,
    // Selection-mode integration.
    enabled: Boolean = true,
    isSelected: Boolean = false,
    onLongClick: () -> Unit = {},
    marqueeActive: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // When enabled == false
    // (selection mode active), bypass SwipeToDismissBox entirely — render the
    // inner SongItem directly in a MatteBlack-backed Box. Swipe gesture is
    // disabled by construction (no SwipeToDismissBox tree exists). Selection
    // and long-press toggle paths route through onClick / onLongClick threaded
    // from the caller.
    if (!enabled) {
        Box(modifier = modifier.background(MatteBlack)) {
            SongItem(
                song = song,
                isPlaying = isPlaying,
                isSelected = isSelected,
                onClick = onClick,
                onLongClick = onLongClick,
                formatTag = formatTag,
                marqueeActive = marqueeActive,
            )
        }
        return
    }

    val dismissState = rememberSwipeToDismissBoxState()
    var isCollapsing by remember { mutableStateOf(false) }
    // Per-row swipe-confirm dialog state. rememberSaveable for rotation
    // survival. dismissState itself is non-saveable —
    // resets to Settled on rotation; the LaunchedEffect re-fires on Settled
    // is a no-op (guard checks EndToStart only), so the dialog continues to
    // own the in-flight confirmation post-rotation.
    var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val collapseHeight by animateDpAsState(
        targetValue = if (isCollapsing) 0.dp else 64.dp,
        animationSpec = tween(250),
        label = "collapseHeight",
    )
    val collapseAlpha by animateFloatAsState(
        targetValue = if (isCollapsing) 0f else 1f,
        animationSpec = tween(200),
        label = "collapseAlpha",
    )

    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
            // Show the single-form confirmation dialog rather than
            // immediately collapsing and removing.
            showConfirmDialog = true
        }
    }

    if (showConfirmDialog) {
        RemoveTracksConfirmDialog(
            singleTrackTitle = song.title,
            bulkCount = 1,
            onConfirm = {
                showConfirmDialog = false
                isCollapsing = true
                scope.launch {
                    // 10ms safety margin past the 250ms collapse tween so the
                    // row visually finishes shrinking before the LazyColumn
                    // removes it (avoids snap-disappear).
                    //
                    // Scope-cancellation note: if
                    // the listener navigates away from PlaylistDetailScreen
                    // within this 260ms window, rememberCoroutineScope cancels
                    // and onRemove() does not fire — the track remains in the
                    // playlist data and reappears on next visit. Narrow window
                    // (250ms+); self-correcting on re-entry; the listener can
                    // re-swipe. Accepted as transient.
                    delay(260)
                    onRemove()
                }
            },
            onDismiss = {
                showConfirmDialog = false
                scope.launch { dismissState.reset() }
            },
        )
    }

    if (isCollapsing) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(max = collapseHeight)
                .alpha(collapseAlpha),
        )
    } else {
        SwipeToDismissBox(
            state = dismissState,
            enableDismissFromStartToEnd = false,
            enableDismissFromEndToStart = true,
            modifier = modifier,
            backgroundContent = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.error.copy(alpha = 0.2f))
                        // padding(horizontal = 20.dp): icon offset within the swipe-reveal
                        // delete background — not screen-edge structural padding.
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Icon(Icons.Filled.Delete, "Remove",
                        tint = MaterialTheme.colorScheme.error)
                }
            },
        ) {
            Box(modifier = Modifier.background(MatteBlack)) {
                SongItem(
                    song = song,
                    isPlaying = isPlaying,
                    isSelected = isSelected,
                    onClick = onClick,
                    onLongClick = onLongClick,
                    formatTag = formatTag,
                    marqueeActive = marqueeActive,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeToDismissGhostItem(
    ghost: GhostDisplayInfo,
    // Called once the listener confirms; its argument restores the row if the removal is refused.
    onRemove: (onRefused: () -> Unit) -> Unit,
    // enabled flag mirrors SwipeToDismissSongItem.
    // onLongClick is accepted for shape symmetry with SwipeToDismissSongItem
    // but is discarded by this wrapper — GhostSongItem has no onLongClick slot
    // (ghost rows are inert to long-press by design; ghosts have no songId and
    // cannot enter selection mode). The caller still passes `onLongClick = {}`
    // per the established pattern, but the value never reaches GhostSongItem.
    enabled: Boolean = true,
    onLongClick: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!enabled) {
        Box(modifier = modifier.background(MatteBlack)) {
            GhostSongItem(
                displayTitle = ghost.displayTitle,
                displayArtist = ghost.displayArtist,
            )
        }
        return
    }

    val dismissState = rememberSwipeToDismissBoxState()
    var isCollapsing by remember { mutableStateOf(false) }
    // Per-row swipe-confirm dialog state. Mirrors SwipeToDismissSongItem.
    var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val collapseHeight by animateDpAsState(
        targetValue = if (isCollapsing) 0.dp else 64.dp,
        animationSpec = tween(250),
        label = "ghostCollapseHeight",
    )
    val collapseAlpha by animateFloatAsState(
        targetValue = if (isCollapsing) 0f else 1f,
        animationSpec = tween(200),
        label = "ghostCollapseAlpha",
    )

    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
            showConfirmDialog = true
        }
    }

    if (showConfirmDialog) {
        RemoveTracksConfirmDialog(
            singleTrackTitle = ghost.displayTitle,
            bulkCount = 1,
            onConfirm = {
                showConfirmDialog = false
                isCollapsing = true
                scope.launch {
                    // 10ms safety margin past the 250ms collapse tween. Same
                    // scope-cancellation note as SwipeToDismissSongItem:
                    // if the listener navigates away within this
                    // 260ms window, the scope cancels and onRemove() does not
                    // fire; the ghost remains in the playlist. Self-correcting
                    // on re-entry. Accepted as transient.
                    //
                    // Re-key note: this row's state is keyed on its ghost AND the whole ghost
                    // list (GhostRowStateKey). Any change to that list inside this window — a
                    // rescan altering the auto-detected rows, say — re-keys the row, which
                    // closes an open confirm dialog and cancels this pending removal; the row
                    // reappears. It fails closed: a removal is never reported that did not happen.
                    delay(260)
                    onRemove {
                        // Refused (a stale index, a changed entry): the Ghost is still in the
                        // playlist, so the row that collapsed under the swipe comes back, and the
                        // swiped-open dismiss state returns to rest — never a false success.
                        isCollapsing = false
                        scope.launch { dismissState.reset() }
                    }
                }
            },
            onDismiss = {
                showConfirmDialog = false
                scope.launch { dismissState.reset() }
            },
        )
    }

    if (isCollapsing) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(max = collapseHeight)
                .alpha(collapseAlpha),
        )
    } else {
        SwipeToDismissBox(
            state = dismissState,
            enableDismissFromStartToEnd = false,
            enableDismissFromEndToStart = true,
            modifier = modifier,
            backgroundContent = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.error.copy(alpha = 0.2f))
                        // padding(horizontal = 20.dp): icon offset within the swipe-reveal
                        // delete background — not screen-edge structural padding.
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Icon(Icons.Filled.Delete, "Remove",
                        tint = MaterialTheme.colorScheme.error)
                }
            },
        ) {
            Box(modifier = Modifier.background(MatteBlack)) {
                GhostSongItem(
                    displayTitle = ghost.displayTitle,
                    displayArtist = ghost.displayArtist,
                )
            }
        }
    }
}

// ---- Dialogs ----

@Composable
private fun ViewUnavailableDialog(
    ghosts: List<GhostDisplayInfo>,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Unavailable Tracks") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                ghosts.forEach { ghost ->
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        Text(
                            text = ghost.displayTitle,
                            color = SoftWhite,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        // S15 / §5.1: an identity is opaque and never displayed — a Ghost born of
                        // another device's THIS_DEVICE_ONLY identity (`saf:…`, `<volume>:<relPath>`)
                        // shows its title alone, never that string. Title and path WRAP, never
                        // ellipsize: any content cut-off is a no-go, and the dialog already scrolls.
                        ghostPathLine(ghost.originalPath)?.let { path ->
                            Text(
                                text = path,
                                color = LocalTextContrastColors.current.tertiary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = WarmWhiteAccent)
            }
        },
    )
}

/**
 * Single + bulk track removal
 * confirmation. Two forms via [singleTrackTitle] (non-null → single form
 * naming the track) and [bulkCount] (count for the bulk-form prose).
 *
 * Structural shell mirrors [RemoveAllGhostsDialog] below — AlertDialog +
 * MatteBlack container + auramiteBorder + VoxDialogTitle + WarmWhiteAccent
 * confirm + DimWhite cancel via dismissButton slot — `registry.D1` canonical
 * dialog form. Both dialogs share an identical Confirm/Cancel two-button
 * shape per registry.D1 dual-action canon. This dialog
 * specializes by exposing single-form (track title cited) and bulk-form
 * (count cited) prose via [singleTrackTitle] / [bulkCount] parameterization.
 */
@Composable
private fun RemoveTracksConfirmDialog(
    singleTrackTitle: String?,
    bulkCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isSingle = singleTrackTitle != null
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(if (isSingle) "Remove Track" else "Remove Tracks") },
        text = {
            Text(
                if (isSingle) {
                    "Remove \"$singleTrackTitle\" from this playlist?"
                } else {
                    "Remove $bulkCount track${if (bulkCount != 1) "s" else ""} from this playlist?"
                },
                color = DimWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Remove", color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = DimWhite)
            }
        },
    )
}

@Composable
private fun RemoveAllGhostsDialog(
    ghostCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Remove Unavailable") },
        text = {
            Text(
                "Remove $ghostCount unavailable track${if (ghostCount != 1) "s" else ""} from this playlist?",
                color = DimWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Remove", color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = DimWhite)
            }
        },
    )
}

/**
 * The rename dialog. With [awaited] null it is the manual dialog, unchanged: [onConfirm] fires and the caller
 * closes it. With [awaited] non-null (a folder playlist) Rename does not close it: the dialog goes inert,
 * awaits the typed result, shows a refusal beneath the name and stays open (the listener edits and tries
 * again), or calls [onFinished] when [awaited] returns null (done, or the playlist is gone). The wait shows an
 * indicator in place of the label only once it passes about 400 ms.
 */
@Composable
private fun RenamePlaylistDialog(
    currentName: String,
    existingNames: Set<String> = emptySet(),
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    duplicateText: String = "A playlist with this name already exists",
    awaited: (suspend (String) -> String?)? = null,
    onFinished: () -> Unit = {},
) {
    var name by remember { mutableStateOf(currentName) }
    val scope = rememberCoroutineScope()
    // The ONE wait machine (AwaitedSubmit), shared with the folder playlist's create dialog.
    val submit = remember(scope) { AwaitedSubmit(scope) }
    val waiting = submit.busy
    val showSpinner = submit.showIndicator
    val refusal = submit.refusal
    val trimmed = name.trim()
    val isDuplicate = trimmed.isNotBlank() && trimmed != currentName && trimmed in existingNames
    val canRename = trimmed.isNotBlank() && trimmed != currentName && !isDuplicate && !waiting

    AlertDialog(
        onDismissRequest = { if (!waiting) onDismiss() },
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Rename Playlist") },
        text = {
            Column {
                TextField(
                    value = name,
                    onValueChange = {
                        name = it
                        submit.clearRefusal()
                    },
                    enabled = !waiting,
                    singleLine = true,
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = SoftWhite,
                        unfocusedTextColor = SoftWhite,
                        cursorColor = WarmWhiteAccent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = if (isDuplicate || refusal != null) MaterialTheme.colorScheme.error else WarmWhiteAccent,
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
                } else if (refusal != null) {
                    Text(
                        refusal,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!canRename) return@TextButton
                    if (awaited == null) {
                        onConfirm(trimmed)
                    } else {
                        submit.submit(action = { awaited(trimmed) }, onSuccess = onFinished)
                    }
                },
                enabled = canRename,
            ) {
                if (showSpinner) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = WarmWhiteAccent, strokeWidth = 2.dp)
                } else {
                    Text("Rename", color = if (canRename) WarmWhiteAccent else DimWhite)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !waiting) { Text("Cancel", color = DimWhite) }
        },
    )
}

// ---- Grouped item model ----

// Visibility: `internal` so that the
// unit-test target `PlaylistDetailScreenIndexTranslationTest` can construct
// fixture instances of these item variants to exercise the pure helper
// `trackIndexFromListItemIndex`. Sealed-interface variants remain confined
// to this file's logic by convention; only the test source root in the same
// module accesses them.
//
// Per-occurrence identity carriers.
// A manual playlist lawfully permits the same song twice ("play this track twice in
// a row" — PlaylistRepository.kt:121, consented via DedupePromptDecision.AddAllAnyway).
// Keying rows on song.id then throws IllegalArgumentException on the duplicate key.
// These carriers give each occurrence a unique id (see ManualRow / OrderedTrack below).
internal sealed interface PlaylistItem {
    data class Header(val text: String) : PlaylistItem
    data class Track(val song: Song, val rowKey: Any) : PlaylistItem
    /** [index] is a unique ordinal within the ghost list — avoids key collisions
     *  when the same path appears multiple times (duplicate M3U entries). */
    data class GhostTrack(val ghost: GhostDisplayInfo, val index: Int) : PlaylistItem
}

/** MANUAL authored-order row. [entryId] is a monotonic,
 *  never-reused id minted per screen lifetime and carried across reorder mutation — NOT
 *  re-derived from position — so a stale drag key resolves to indexOfFirst → -1 (a safe
 *  dropped move) rather than a coincidental wrong-occurrence match. Adapts
 *  QueueManager.entryId (TrackQueue.kt:45-51). View-layer only; never persisted.
 *  `internal` (not `private`) for unit-test construction, mirroring PlaylistItem. */
internal data class ManualRow(val entryId: Long, val songId: Long)

/** A resolved playlist row paired with its Compose [rowKey], unique within one listItems
 *  build so keys never collide on lawfully-duplicated songs (a duplicate-key crash, in BOTH
 *  manual and sorted modes — resolvedSongs is one-Song-per-entry, `derivePlaylistDetail` in PlaylistGhostRows.kt).
 *  MANUAL carries the stable monotonic [ManualRow.entryId] (a Long — the sh.calvin.reorderable
 *  onMove `from.key as? Long` path depends on it). Sorted modes carry an IDENTITY-STABLE key
 *  from [sortedRowKeys] (bare song.id for a unique song, "id#n" only for a true duplicate) so
 *  removing or re-sorting one song does NOT rekey the unaffected rows — a positional ordinal
 *  would churn every following row's key and break animateItem continuity on removal/re-sort.
 *  `internal` for unit-test construction. */
internal data class OrderedTrack(val rowKey: Any, val song: Song)

/**
 * Pure helper: assign IDENTITY-STABLE Compose keys to a
 * sorted (non-reorderable) row list. A song appearing once is keyed on its bare `song.id`
 * — stable across removal/re-sort of OTHER rows, so their animateItem continuity holds. A
 * song appearing more than once (a lawful duplicate) is disambiguated as "id#n" per
 * occurrence, confining the only possible key churn to within that duplicate group.
 * `internal` for unit-test access.
 */
internal fun sortedRowKeys(songsInOrder: List<Song>): List<OrderedTrack> {
    val duplicated = songsInOrder.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
    val occurrence = HashMap<Long, Int>()
    return songsInOrder.map { s ->
        val key: Any = if (s.id !in duplicated) {
            s.id
        } else {
            val n = occurrence.getOrDefault(s.id, 0)
            occurrence[s.id] = n + 1
            "${s.id}#$n"
        }
        OrderedTrack(key, s)
    }
}

/**
 * Pure helper: project the MANUAL authored order
 * ([ManualRow]s) onto resolved [OrderedTrack]s, carrying each occurrence's STABLE
 * [ManualRow.entryId] through the mapNotNull. A songId absent from [songs] (deleted
 * from the library) drops out WITH its id — the surviving rows keep their own ids, so
 * positions must never be re-zipped afterward. `internal` for unit-test access, mirroring
 * [trackIndexFromListItemIndex].
 */
internal fun manualOrderedTracks(order: List<ManualRow>, songs: List<Song>): List<OrderedTrack> {
    val songMap = songs.associateBy { it.id }
    // rowKey = the stable monotonic ManualRow.entryId (Long) — the onMove Long-cast path.
    return order.mapNotNull { row -> songMap[row.songId]?.let { OrderedTrack(row.entryId, it) } }
}

/**
 * Pure helper: reconcile the local mirror to a new
 * authored [newOrder] (songIds) while PRESERVING each surviving occurrence's [ManualRow.entryId].
 * Each songId's existing entryIds are reused in order; a fresh id is minted only when [newOrder]
 * has MORE occurrences of a songId than [old] (a genuinely-new entry). Preserving ids keeps
 * surviving rows' Compose keys stable across an external structural change, so their in-flight
 * composables are not disposed and unaffected rows animate rather than pop. `internal` for test.
 */
internal fun reconcileManualRows(
    old: List<ManualRow>,
    newOrder: List<Long>,
    mint: () -> Long,
): List<ManualRow> {
    val pools = HashMap<Long, ArrayDeque<Long>>()
    for (row in old) pools.getOrPut(row.songId) { ArrayDeque() }.addLast(row.entryId)
    return newOrder.map { songId -> ManualRow(pools[songId]?.removeFirstOrNull() ?: mint(), songId) }
}

/**
 * Pure helper: resolve a swiped row to a resolved-track
 * index. MANUAL → the exact authored occurrence (by stable [rowKey] == entryId). Sorted →
 * the first entry matching [songId] (duplicates are content-identical, so removing any one
 * removes "one, not both"). Returns -1 when unresolvable (the caller drops the removal).
 * `internal` for unit-test access.
 */
internal fun resolveSwipeTargetIndex(
    isManual: Boolean,
    order: List<ManualRow>,
    rowKey: Any,
    songId: Long,
    entryOrder: List<Long>?,
): Int =
    if (isManual) order.indexOfFirst { it.entryId == rowKey }
    else entryOrder?.indexOf(songId) ?: -1

/**
 * Pure helper: resolve a reorder gesture's from/to
 * endpoints into resolved-track indices in [order], by STABLE entryId (indexOfFirst) not by
 * value — so dragging the 2nd occurrence of a duplicated song targets THAT occurrence, not
 * the first. A stale/rebuilt [fromKey] or [toKey] finds no match → returns null so the
 * caller drops the move (never a wrong-occurrence move). A null [toKey] (drop onto a
 * Header/Ghost row) falls back to list-index translation via [trackIndexFromListItemIndex].
 * `internal` for unit-test access.
 */
internal fun resolveReorderTargets(
    order: List<ManualRow>,
    fromKey: Long,
    toKey: Long?,
    listItems: List<PlaylistItem>,
    toIndex: Int,
): Pair<Int, Int>? {
    val fromTrack = order.indexOfFirst { it.entryId == fromKey }
    val toTrack = if (toKey != null) {
        order.indexOfFirst { it.entryId == toKey }
    } else {
        trackIndexFromListItemIndex(listItems, toIndex) ?: -1
    }
    if (fromTrack < 0 || toTrack < 0 || fromTrack !in order.indices || toTrack !in order.indices) {
        return null
    }
    return fromTrack to toTrack
}

/**
 * Build grouped items with section headers for Artist/Album/Folder sorts.
 * Title and Manual remain flat (no grouping — listener's authored order
 * carries its own structure, not a derived grouping). Ghost entries appended
 * at the end under an "Unavailable" header.
 */
// `internal` (not `private`) for unit-test access — a test
// verifies that a lawfully-duplicated song yields DISTINCT Track keys (the duplicate-key crash class).
internal fun buildPlaylistItems(
    orderedTracks: List<OrderedTrack>,
    sortMode: PlaylistSortMode,
    collator: java.text.Collator,
    ghosts: List<GhostDisplayInfo>,
): List<PlaylistItem> {
    val items = mutableListOf<PlaylistItem>()

    if (orderedTracks.isNotEmpty()) {
        val groupKey: ((Song) -> String)? = when (sortMode) {
            PlaylistSortMode.ARTIST -> { song -> if (song.artist == "<unknown>") "Unknown" else song.artist }
            PlaylistSortMode.ALBUM -> { song -> if (song.album == "<unknown>") "Unknown" else song.album }
            PlaylistSortMode.FOLDER -> { song -> song.folderPath.ifEmpty { "/" } }
            else -> null
        }

        if (groupKey == null) {
            // Key every Track on its per-occurrence
            // rowKey (unique), never song.id (collides on lawful duplicates).
            items.addAll(orderedTracks.map { PlaylistItem.Track(it.song, it.rowKey) })
        } else {
            var lastGroup: String? = null
            for (row in orderedTracks) {
                val song = row.song
                val group = groupKey(song)
                val isSameGroup = lastGroup != null && collator.compare(group, lastGroup) == 0
                if (!isSameGroup) {
                    items.add(PlaylistItem.Header(group))
                    lastGroup = group
                }
                items.add(PlaylistItem.Track(song, row.rowKey))
            }
        }
    }

    // Ghost entries at the end under a section header
    if (ghosts.isNotEmpty()) {
        items.add(PlaylistItem.Header("Unavailable"))
        items.addAll(ghosts.mapIndexed { i, g -> PlaylistItem.GhostTrack(g, i) })
    }

    return items
}


// Section header via VoxScreenHeader.
// Accent mapping:
//   text == "Unavailable" → HeaderAccent.Warning  (WarningAmber — status signal)
//   isBitPerfect           → HeaderAccent.Fidelity (BadgeBitPerfect)
//   else                   → HeaderAccent.Neutral
// rowTint = true per registry.H11 (in-list section divider grouping content).
// VoxScreenHeader internally handles top + lux spacing. External vertical padding is
// voxDims.spacerXs applied on the call-site column (handled at call sites below).

@Composable
private fun PlaylistSectionHeader(
    text: String,
    isBitPerfect: Boolean = false,
    // Modifier slot threaded so LazyColumn item-content roots receive
    // Modifier.animateItem(), so headers animate rather than snap during
    // reorder.
    modifier: Modifier = Modifier,
) {
    val accent = when {
        text == "Unavailable" -> HeaderAccent.Warning
        isBitPerfect -> HeaderAccent.Fidelity
        else -> HeaderAccent.Neutral
    }
    VoxScreenHeader(
        title = text,
        modifier = modifier,
        rowTint = true,
        accent = accent,
        lockAtFloor = true,
    )
}

/**
 * Pure helper: translates a LazyColumn item index into a resolved-track-list
 * index. Returns the count of [PlaylistItem.Track] entries at indices
 * `[0, lazyIndex)` (strictly before [lazyIndex], exclusive upper bound), or
 * `null` if [lazyIndex] is out of bounds (`< 0` or `>= listItems.size`) OR if
 * `listItems[lazyIndex]` is NOT a `PlaylistItem.Track` (i.e., points at a
 * Header or GhostTrack — neither addressable in resolved-track-list space).
 *
 * Consumed by the
 * `rememberReorderableLazyListState` onMove callback to translate drag
 * endpoints from LazyColumn-item space into resolved-track space before
 * dispatching through [PlaylistDetailScreen]'s `onMoveTrack` callback.
 *
 * Worked example: `listItems = [T0, T1, H, T2, G]`, `lazyIndex = 3` (T2)
 * → Track entries at indices [0, 3) are T0 and T1 → returns 2 (the
 * 0-based resolved index of T2 in the Track-only sublist).
 *
 * Visibility: `internal` for unit-test access from the same module
 * (`PlaylistDetailScreenIndexTranslationTest.kt`).
 */
internal fun trackIndexFromListItemIndex(
    listItems: List<PlaylistItem>,
    lazyIndex: Int,
): Int? {
    if (lazyIndex < 0 || lazyIndex >= listItems.size) return null
    if (listItems[lazyIndex] !is PlaylistItem.Track) return null
    var count = 0
    for (i in 0 until lazyIndex) {
        if (listItems[i] is PlaylistItem.Track) count++
    }
    return count
}

private fun buildFormatTag(song: Song): String? {
    if (song.isDsd) return "DSD"
    val depth = song.bitDepth?.let { "${it}-bit" }
    val rate = song.sampleRate?.let {
        if (it % 1000 == 0) "${it / 1000} kHz" else "${"%.1f".format(it / 1000.0)} kHz"
    }
    val parts = listOfNotNull(depth, rate)
    return if (parts.isNotEmpty()) parts.joinToString(" · ") else null
}
