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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.FolderTreeBuilder
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.FromFolderGate
import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollView
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts

/**
 * The Rite of the Rooted Scroll's G2 surfaces, on the REAL screens (the list screen with its header row and its
 * folder-playlist cards, the folder picker, the create dialog's body, the playlist detail) at the existing
 * `@PreviewTest` classes: Compact 320x600 (also the "Compact-Short" cell: 600 dp is below the 700 dp short-screen
 * line), Regular 390x844, Large 430x932 and the tablet landscape canvas 1280x800.
 *
 * TA1 (what tested): the header row at Compact 320 (ONE row: 278.4 dp of the 280 dp available, 1.6 dp to spare),
 * at 300 dp (`HeaderRowNarrow`, the wrapped 2 + 2: it wraps below about 318 dp), Regular (one row), Large, and the
 * two-pane left pane at its 360 clamp; the picker at the root, at depth (Regular and Compact), pending, with no library and
 * with only untraceable sources; the create dialog's body with the switch on, and at Compact with the zero-count
 * warning (a dialog window is not captured, so the body is drawn inline in a dialog-width column, the
 * `HereticalSurfacePreviews` idiom); the cards (Members, Pending, NoTracks, Unavailable) stacked per class, with a
 * deep-folder playlist at Compact (drawn on a 320 x 1400 dp canvas, so the deep-folder, NoTracks and Unavailable
 * cards are all visible; a card shows no folder path, the detail page does); the detail (Members, Pending,
 * NoTracks at Regular; Compact Members with a three-line rule line; and, since G3, the listener's order with its
 * drag handles and the five sort chips at Regular and at Compact, and the page under the Folder chip, which lists
 * the folder's own order); the two-pane landscape Playlists with the folder-playlist group and its detail.
 *
 * TA2 (user-observable): the New / From Folder / Import / Export row stays one row down to about 318 dp and wraps
 * by pairs below it, and never cuts a label; every
 * state of a folder playlist's card says only what the Engine knows (a blank count while waiting, never "0 tracks"
 * over an unread library); a long folder path wraps in the dialog, runs on one marqueeing line on the page, and is
 * never cut off (the card carries no path); the picker shows a count only where it can be vouched for.
 *
 * TA3 (semantics): Preserves Rooted Scroll section 5.4 (every surface), Geometric Canon (screen-class buckets, no
 * content cut-off) and `registry.L2` "Header action row: pair-wrap" (Geometricus P1-1; the figures corrected, the blessing
 * re-affirmed by the Regent 2026-10-29); I4 for every Pending cell.
 */

// ---- fixtures ----

private const val INTERNAL = "/storage/emulated/0"
private const val DEEP = "$INTERNAL/Music/Classical/Romantic Era/Piano Concertos and Other Works for Solo Piano"

private fun song(id: Long, folder: String, title: String = "Track $id", artist: String = "Ana Vidovic") = Song(
    id = id,
    title = title,
    artist = artist,
    album = "Album",
    albumId = 1L,
    durationMs = 180_000L + id * 7_000L,
    uri = "content://media/audio/$id",
    albumArtUri = null,
    folderPath = folder,
    dateAdded = 1_700_000_000L + id,
    bitDepth = 24,
    sampleRate = 96_000,
    trackNumber = id.toInt(),
)

private val libraryFixture: List<Song> =
    (1L..2L).map { song(it, "$INTERNAL/Music/Rock") } +
        (3L..5L).map { song(it, "$INTERNAL/Music/Rock/Live") } +
        (6L..9L).map { song(it, "$INTERNAL/Music/Jazz") } +
        (10L..11L).map { song(it, "$INTERNAL/Podcasts") } +
        (12L..13L).map { song(it, "/storage/A1B2-C3D4/Albums") }

private val treeFixture: List<FolderNode> = FolderTreeBuilder.build(libraryFixture)

private val opaqueTree: List<FolderNode> =
    FolderTreeBuilder.build((20L..22L).map { song(it, "saf:content://tree/primary%3AMusic") })

private val ruleMembers = RootedScroll("r-rock", "Rock", "$INTERNAL/Music/Rock", includeSubfolders = true)
private val rulePending = RootedScroll("r-jazz", "Jazz", "$INTERNAL/Music/Jazz", includeSubfolders = false)
private val ruleNoTracks = RootedScroll("r-gone", "Spoken Word", "$INTERNAL/Audiobooks", includeSubfolders = false)
private val ruleUnavailable = RootedScroll("r-card", "Card Albums", "/storage/A1B2-C3D4/Albums", includeSubfolders = true)
private val ruleDeep = RootedScroll("r-deep", "Piano Concertos", DEEP, includeSubfolders = true)

private val rockSongs = libraryFixture.filter { it.folderPath.startsWith("$INTERNAL/Music/Rock") }
private val cardSongs = libraryFixture.filter { it.folderPath.startsWith("/storage/A1B2-C3D4") }
private val deepSongs = (30L..33L).map { song(it, DEEP) }

private fun stackViews(): List<RootedScrollView> = listOf(
    RootedScrollView(ruleMembers, rockSongs, settled = true),
    RootedScrollView(ruleNoTracks, emptyList(), settled = true),
    // The view carries its own unavailable members: every card song sits on the unreachable card.
    RootedScrollView(ruleUnavailable, cardSongs, settled = true, unavailable = cardSongs),
)

private val manualFixture = listOf(
    PlaylistRepository.Playlist("m1", "Evening Listening", listOf(1L, 6L, 7L).map { PlaylistRepository.PlaylistEntry.Resolved(it) }),
)

@Composable
private fun ThemedFrame(dims: VoxDimensions, content: @Composable () -> Unit) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(Modifier.fillMaxSize().background(MatteBlack)) { content() }
        }
    }
}

@Composable
private fun RootedListFrame(
    dims: VoxDimensions,
    rules: List<RootedScroll>,
    views: List<RootedScrollView>,
    manual: List<PlaylistRepository.Playlist> = emptyList(),
    gate: FromFolderGate = FromFolderGate.AVAILABLE,
    unreadable: Boolean = false,
) {
    ThemedFrame(dims) {
        PlaylistListScreen(
            hasDac = false,
            deviceName = null,
            bitPerfectTracks = emptyList(),
            scanProgress = null,
            manualPlaylists = manual,
            allSongs = libraryFixture,
            onPopulateBitPerfect = {},
            onClearBitPerfect = {},
            onBitPerfectTap = {},
            onManualPlaylistTap = {},
            onCreatePlaylist = {},
            onImport = {},
            onExport = {},
            onFromFolder = {},
            fromFolderGate = gate,
            rootedRules = rules,
            rootedScrolls = RootedScrolls.Ready(views),
            rootedLoaded = true,
            rootedUnreadable = unreadable,
            folderTree = treeFixture,
        )
    }
}

// ---- 2. the header row ----

@PreviewTest
@Preview(name = "RootedHeaderRow — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun HeaderRowCompact() = RootedListFrame(VoxDimensions.from(320, 600), emptyList(), emptyList(), manual = manualFixture)

@PreviewTest
@Preview(name = "RootedHeaderRow — Narrow 300×600 (the wrapped 2 + 2)", widthDp = 300, heightDp = 600)
@Composable
private fun HeaderRowNarrow() = RootedListFrame(VoxDimensions.from(300, 600), emptyList(), emptyList(), manual = manualFixture)

@PreviewTest
@Preview(name = "RootedHeaderRow — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderRowRegular() = RootedListFrame(VoxDimensions.from(390, 844), emptyList(), emptyList(), manual = manualFixture)

@PreviewTest
@Preview(name = "RootedHeaderRow — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun HeaderRowLarge() = RootedListFrame(VoxDimensions.from(430, 932), emptyList(), emptyList(), manual = manualFixture)

@PreviewTest
@Preview(name = "RootedHeaderRow — two-pane left pane 360×800", widthDp = 360, heightDp = 800)
@Composable
private fun HeaderRowLeftPane() =
    RootedListFrame(VoxDimensions.from(360, 800, VoxOrientation.Landscape), emptyList(), emptyList(), manual = manualFixture)

@PreviewTest
@Preview(name = "RootedHeaderRow — From Folder dimmed, empty library — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderRowEmptyTree() =
    RootedListFrame(VoxDimensions.from(390, 844), emptyList(), emptyList(), gate = FromFolderGate.EMPTY_TREE)

@PreviewTest
@Preview(name = "RootedHeaderRow — store unreadable — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderRowUnreadable() =
    RootedListFrame(VoxDimensions.from(390, 844), emptyList(), emptyList(), gate = FromFolderGate.UNREADABLE, unreadable = true)

// ---- 5. the cards, stacked per class (Members, Pending, NoTracks, Unavailable) ----

private val stackRules = listOf(ruleMembers, rulePending, ruleNoTracks, ruleUnavailable)

@PreviewTest
@Preview(name = "RootedCards — Compact 320×1400 (a deep-folder playlist shows no path)", widthDp = 320, heightDp = 1400)
@Composable
private fun CardsCompact() = RootedListFrame(
    VoxDimensions.from(320, 1400),
    stackRules + ruleDeep,
    stackViews() + RootedScrollView(ruleDeep, deepSongs, settled = true),
)

@PreviewTest
@Preview(name = "RootedCards — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun CardsRegular() = RootedListFrame(VoxDimensions.from(390, 844), stackRules, stackViews())

@PreviewTest
@Preview(name = "RootedCards — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun CardsLarge() = RootedListFrame(VoxDimensions.from(430, 932), stackRules, stackViews())

// ---- 3. the picker ----

@Composable
private fun PickerFrame(
    dims: VoxDimensions,
    tree: List<FolderNode> = treeFixture,
    ready: Boolean = true,
    settled: Boolean = true,
    navStack: List<String> = emptyList(),
) {
    ThemedFrame(dims) {
        RootedFolderPickerScreen(
            tree = tree,
            librarySongsReady = ready,
            settled = settled,
            rebuildPending = false,
            removableCount = RootedDisplayPath.removableCountOf(tree, emptyList()),
            navStack = navStack,
            onNavStackChange = {},
            onChoose = {},
            onBack = {},
        )
    }
}

@PreviewTest
@Preview(name = "RootedPicker — Root — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PickerRootRegular() = PickerFrame(VoxDimensions.from(390, 844))

@PreviewTest
@Preview(name = "RootedPicker — Depth — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PickerDepthRegular() =
    PickerFrame(VoxDimensions.from(390, 844), navStack = listOf(INTERNAL, "$INTERNAL/Music", "$INTERNAL/Music/Rock"))

@PreviewTest
@Preview(name = "RootedPicker — Depth — Compact-Short 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun PickerDepthCompact() =
    PickerFrame(VoxDimensions.from(320, 600), navStack = listOf(INTERNAL, "$INTERNAL/Music", "$INTERNAL/Music/Rock"))

@PreviewTest
@Preview(name = "RootedPicker — Pending — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PickerPendingRegular() = PickerFrame(VoxDimensions.from(390, 844), tree = emptyList(), ready = false, settled = false)

@PreviewTest
@Preview(name = "RootedPicker — no library — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PickerNoLibraryRegular() = PickerFrame(VoxDimensions.from(390, 844), tree = emptyList())

@PreviewTest
@Preview(name = "RootedPicker — only untraceable sources — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PickerOnlyOpaqueRegular() = PickerFrame(VoxDimensions.from(390, 844), tree = opaqueTree)

// ---- 4. the create dialog's body, inline ----

@Composable
private fun CreateBodyFrame(dims: VoxDimensions, folder: String, includeSubfolders: Boolean, count: Int?) {
    val removable = RootedDisplayPath.removableCountOf(treeFixture, emptyList())
    ThemedFrame(dims) {
        Column(
            Modifier
                .width(280.dp)
                .background(Color(0xFF1C1C1C))
                .padding(24.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(RootedScrollTexts.CREATE_TITLE, style = MaterialTheme.typography.titleMedium, color = DimWhite)
            RootedCreateBody(
                path = RootedDisplayPath.display(folder, removable),
                includeSubfolders = includeSubfolders,
                onIncludeSubfolders = {},
                enabled = true,
                count = count,
            )
        }
    }
}

@PreviewTest
@Preview(name = "RootedCreateBody — switch on — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun CreateBodyRegular() =
    CreateBodyFrame(VoxDimensions.from(390, 844), "$INTERNAL/Music/Rock", includeSubfolders = true, count = 5)

@PreviewTest
@Preview(name = "RootedCreateBody — zero-count warning — Compact-Short 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun CreateBodyCompactZero() =
    CreateBodyFrame(VoxDimensions.from(320, 600), "$INTERNAL/Music", includeSubfolders = false, count = 0)

@PreviewTest
@Preview(name = "RootedCreateBody — count blank while unsettled — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun CreateBodyPending() =
    CreateBodyFrame(VoxDimensions.from(390, 844), "$INTERNAL/Music/Rock", includeSubfolders = false, count = null)

// ---- 6. the detail ----

@Composable
private fun DetailFrame(
    dims: VoxDimensions,
    rule: RootedScroll,
    members: List<Song>,
    pending: Boolean = false,
    emptyText: String? = null,
    emptyAction: String? = null,
    unreachable: Set<Long> = emptySet(),
    listenerOrder: List<Long>? = null,
    initialSortMode: PlaylistSortMode? = null,
    reorderBusy: Boolean = false,
) {
    val removable = RootedDisplayPath.removableCountOf(treeFixture, emptyList())
    ThemedFrame(dims) {
        PlaylistDetailScreen(
            playlistName = rule.name,
            songs = members,
            currentPlayingUri = null,
            isBitPerfect = false,
            deviceInfo = RootedScrollTexts.ruleLine(RootedDisplayPath.display(rule.folder, removable), rule.includeSubfolders),
            deviceInfoMarquee = true,
            // The route's wiring: the page opens on the listener's order (MANUAL, with its handles), and the
            // Folder chip sorts by the folder's own order, which the members are listed in here.
            entryOrder = listenerOrder ?: members.map { it.id },
            folderOrder = members.map { it.id },
            onOrderSettled = {},
            reorderBusy = reorderBusy,
            initialSortMode = initialSortMode,
            onSongTap = { _, _ -> },
            onPlayAll = {},
            onShuffleAll = {},
            onBack = {},
            onRenameAwaited = { null },
            emptyText = emptyText,
            emptyActionLabel = emptyAction,
            onEmptyAction = if (emptyAction != null) ({}) else null,
            unavailableMembers = members.filter { it.id in unreachable }.map {
                GhostDisplayInfo(originalPath = "", displayTitle = it.title, displayArtist = it.artist)
            },
            pending = pending,
        )
    }
}

@PreviewTest
@Preview(name = "RootedDetail — Members — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailMembersRegular() = DetailFrame(VoxDimensions.from(390, 844), ruleMembers, rockSongs)

@PreviewTest
@Preview(name = "RootedDetail — Members with unavailable — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailUnavailableRegular() =
    DetailFrame(VoxDimensions.from(390, 844), ruleUnavailable, cardSongs, unreachable = cardSongs.map { it.id }.toSet())

@PreviewTest
@Preview(name = "RootedDetail — Pending — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailPendingRegular() = DetailFrame(VoxDimensions.from(390, 844), rulePending, emptyList(), pending = true)

@PreviewTest
@Preview(name = "RootedDetail — NoTracks (folder absent) — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailNoTracksRegular() = DetailFrame(
    VoxDimensions.from(390, 844), ruleNoTracks, emptyList(),
    emptyText = RootedScrollTexts.noTracksAbsent("Audiobooks") + "\n\n" + RootedScrollTexts.NO_TRACKS_MOVED_HINT,
)

@PreviewTest
@Preview(name = "RootedDetail — NoTracks (direct, with action) — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailNoTracksDirectRegular() = DetailFrame(
    VoxDimensions.from(390, 844), rulePending, emptyList(),
    emptyText = RootedScrollTexts.noTracksDirect("Jazz"), emptyAction = RootedScrollTexts.INCLUDE_SUBFOLDERS,
)

@PreviewTest
@Preview(name = "RootedDetail — Members, three-line rule line — Compact-Short 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun DetailMembersCompactDeepPath() = DetailFrame(VoxDimensions.from(320, 600), ruleDeep, deepSongs)

@PreviewTest
@Preview(name = "RootedDetail — Members, the listener's order with handles and five chips — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailListenerOrderRegular() =
    DetailFrame(VoxDimensions.from(390, 844), ruleMembers, rockSongs, listenerOrder = listOf(4L, 1L, 5L, 2L, 3L))

@PreviewTest
@Preview(name = "RootedDetail — Members, the listener's order, five chips at the floor — Compact-Short 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun DetailListenerOrderCompact() =
    DetailFrame(VoxDimensions.from(320, 600), ruleMembers, rockSongs, listenerOrder = listOf(4L, 1L, 5L, 2L, 3L))

@PreviewTest
@Preview(name = "RootedDetail — Folder chip, the folder's own order — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailFolderChipRegular() = DetailFrame(
    VoxDimensions.from(390, 844), ruleMembers, rockSongs,
    listenerOrder = listOf(4L, 1L, 5L, 2L, 3L), initialSortMode = PlaylistSortMode.FOLDER,
)

@PreviewTest
@Preview(name = "RootedDetail — Members, handles inert and dimmed while a drag could not be saved — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DetailHandlesInertRegular() = DetailFrame(
    VoxDimensions.from(390, 844), ruleMembers, rockSongs,
    listenerOrder = listOf(4L, 1L, 5L, 2L, 3L), reorderBusy = true,
)

// ---- 7. two-pane landscape Playlists ----

@PreviewTest
@Preview(name = "RootedTwoPane — Playlists with the group and its detail — 1280×800", widthDp = 1280, heightDp = 800)
@Composable
private fun TwoPaneLandscape() {
    val left = VoxDimensions.from(360, 800, VoxOrientation.Landscape)
    val right = VoxDimensions.from(919, 800, VoxOrientation.Landscape)
    VoxMachinaSecundusTheme {
        Row(Modifier.fillMaxSize().background(MatteBlack)) {
            CompositionLocalProvider(LocalVoxDimensions provides left) {
                Box(Modifier.width(360.dp).fillMaxHeight()) {
                    PlaylistListScreen(
                        hasDac = false,
                        deviceName = null,
                        bitPerfectTracks = emptyList(),
                        scanProgress = null,
                        manualPlaylists = manualFixture,
                        allSongs = libraryFixture,
                        onPopulateBitPerfect = {},
                        onClearBitPerfect = {},
                        onBitPerfectTap = {},
                        onManualPlaylistTap = {},
                        onCreatePlaylist = {},
                        onImport = {},
                        onExport = {},
                        onFromFolder = {},
                        rootedRules = listOf(ruleMembers),
                        rootedScrolls = RootedScrolls.Ready(listOf(RootedScrollView(ruleMembers, rockSongs, settled = true))),
                        folderTree = treeFixture,
                    )
                }
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(Color(0xFF333333)))
            CompositionLocalProvider(LocalVoxDimensions provides right) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    PlaylistDetailScreen(
                        playlistName = ruleMembers.name,
                        songs = rockSongs,
                        currentPlayingUri = null,
                        isBitPerfect = false,
                        deviceInfo = RootedScrollTexts.ruleLine(
                            RootedDisplayPath.display(ruleMembers.folder, 0), ruleMembers.includeSubfolders,
                        ),
                        deviceInfoMarquee = true,
                        entryOrder = rockSongs.map { it.id },
                        folderOrder = rockSongs.map { it.id },
                        onOrderSettled = {},
                        onSongTap = { _, _ -> },
                        onPlayAll = {},
                        onShuffleAll = {},
                        onRenameAwaited = { null },
                    )
                }
            }
        }
    }
}
