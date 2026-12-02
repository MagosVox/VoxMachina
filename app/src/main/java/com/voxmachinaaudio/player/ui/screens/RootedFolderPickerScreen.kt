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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.resolveFolderNode
import com.voxmachinaaudio.player.data.rooted.PickerPosture
import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.data.rooted.RootedPickerModel
import com.voxmachinaaudio.player.ui.components.CogitatingSigil
import com.voxmachinaaudio.player.ui.components.FolderListRow
import com.voxmachinaaudio.player.ui.components.FolderNavRow
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts

/**
 * The folder picker of "New Playlist From Folder": a drill-down over the
 * library's folder tree, like the scope picker (the shared [FolderListRow], breadcrumb and
 * navigation helpers), with one pinned action that chooses the folder the listener stands in.
 *
 * It is a host-hoisted LAYER, not a navigation destination: the host owns [navStack] and whether the
 * picker is open, so the picker survives rotation, a narrow/two-pane switch and process death; narrow it
 * replaces the Playlists screen, two-pane the left pane only. A tap on a row only drills in; the action is
 * absent at the root (a volume is chosen only after standing in it, where the action shows its full count).
 *
 * **Back.** System Back at depth steps up one level, at the root leaves the picker; the header's glyph leaves
 * the picker from anywhere ([onBack]); the in-body chevron and the breadcrumb navigate within it.
 *
 * **Pending.** While the library is not trusted the screen states nothing about it: no folders, no
 * "empty", no counts and no action. Counts are blank while a scan is in flight, though the folders themselves
 * (what the scan has found so far) may be drilled. A restored [navStack] that no longer resolves is truncated
 * to the root on the first trusted tree, never left dangling beneath a root view once the tree is READY. Until
 * then the held stack is kept, so while Pending its breadcrumb shows over the Pending body with no up chevron
 * (the unread tree cannot resolve it yet).
 *
 * [settled] is `librarySongsReady && libraryScanCompleted && !isScanning`; [rebuildPending] raises the Library's
 * cogitating sigil in the Pending body, as the detail page's pending branch does.
 */
@Composable
fun RootedFolderPickerScreen(
    tree: List<FolderNode>,
    librarySongsReady: Boolean,
    settled: Boolean,
    rebuildPending: Boolean,
    removableCount: Int,
    navStack: List<String>,
    onNavStackChange: (List<String>) -> Unit,
    onChoose: (path: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val counts = remember(tree) { RootedPickerModel.recursiveCounts(tree) }
    val posture = RootedPickerModel.posture(librarySongsReady, settled, tree, counts)

    // A restored stack that no longer resolves is truncated, once the tree can be trusted.
    LaunchedEffect(tree, posture, navStack) {
        if (posture == PickerPosture.READY && navStack.isNotEmpty() && !RootedPickerModel.stackResolves(tree, navStack)) {
            onNavStackChange(emptyList())
        }
    }

    val currentNode = remember(tree, navStack) { resolveFolderNode(tree, navStack) }
    val atRoot = currentNode == null
    val level = currentNode?.subfolders ?: tree
    val folders = remember(level, counts) { RootedPickerModel.listable(level, counts) }
    val opaque = if (atRoot) RootedPickerModel.opaqueNode(level) else null
    val breadcrumbSegments = remember(navStack, removableCount) {
        navStack.map { RootedDisplayPath.leafName(it, removableCount) }
    }

    // Back: up one level at depth; at the root the picker closes.
    BackHandler {
        if (navStack.isNotEmpty()) onNavStackChange(navStack.dropLast(1)) else onBack()
    }

    ReadingColumnHost(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            VoxScreenHeader(title = RootedScrollTexts.PICKER_TITLE, onBack = onBack)
            Spacer(modifier = Modifier.height(voxDims.spacerLg))

            if (posture == PickerPosture.READY && atRoot) {
                Text(
                    text = RootedScrollTexts.PICKER_ROOT_HINT + " " + RootedScrollTexts.PICKER_ONLY_WITH_TRACKS,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
                )
            }

            // Navigation row: [up chevron] [breadcrumb ...], the picker's own row.
            FolderNavRow(
                atRoot = atRoot,
                onUp = { onNavStackChange(navStack.dropLast(1)) },
                segments = breadcrumbSegments,
                onRootTap = { onNavStackChange(emptyList()) },
                onSegmentTap = { index -> onNavStackChange(navStack.take(index + 1)) },
                upContentDescription = RootedScrollTexts.NAVIGATE_UP,
            )

            when (posture) {
                PickerPosture.PENDING -> PickerPendingBody(rebuildPending, Modifier.weight(1f))
                PickerPosture.NO_LIBRARY -> PickerStatement(RootedScrollTexts.PICKER_NO_LIBRARY, Modifier.weight(1f))
                PickerPosture.ONLY_OPAQUE -> Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = RootedScrollTexts.PICKER_ONLY_OPAQUE,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.secondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                    )
                    opaque?.let { OtherSourcesRow(it) }
                }
                PickerPosture.READY -> {
                    val listState = rememberLazyListState()
                    LaunchedEffect(currentNode) { listState.scrollToItem(0) }
                    if (folders.isEmpty() && !atRoot) {
                        // A leaf folder: nothing to drill into, so say so above its action.
                        PickerStatement(RootedScrollTexts.PICKER_LEAF, Modifier.weight(1f))
                    } else {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(bottom = voxDims.spacerMd),
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        ) {
                            items(folders, key = { it.path }) { folder ->
                                val subfolders = RootedPickerModel.listable(folder.subfolders, counts).size
                                FolderListRow(
                                    name = RootedDisplayPath.leafName(folder.path, removableCount),
                                    subtitle = if (settled) {
                                        RootedScrollTexts.pickerRowSubtitle(subfolders, counts[folder.path] ?: 0)
                                    } else {
                                        PENDING_BLANK
                                    },
                                    enabled = true,
                                    onClick = { onNavStackChange(navStack + folder.path) },
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.ChevronRight,
                                        contentDescription = null,
                                        tint = DimWhite,
                                        modifier = Modifier.size(voxDims.glyphSm),
                                    )
                                }
                            }
                            if (opaque != null) {
                                item(key = opaque.path) { OtherSourcesRow(opaque) }
                            }
                        }
                    }
                }
            }

            // The pinned action: depth only, and only when the library can be read.
            if (posture == PickerPosture.READY && currentNode != null) {
                HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
                val name = RootedDisplayPath.leafName(currentNode.path, removableCount)
                val total = counts[currentNode.path] ?: 0
                val label = if (settled) {
                    RootedScrollTexts.chooseAction(name) + "\n" +
                        RootedScrollTexts.chooseCount(total, RootedPickerModel.listable(currentNode.subfolders, counts).isNotEmpty())
                } else {
                    RootedScrollTexts.chooseAction(name)
                }
                FilledTonalButton(
                    onClick = { onChoose(currentNode.path) },
                    shape = RoundedCornerShape(voxDims.spacerXs),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                        contentColor = WarmWhiteAccent,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** The Other Sources node: tracks the Engine cannot trace to a folder. A disabled row with its reason; never chosen. */
@Composable
private fun OtherSourcesRow(node: FolderNode) {
    FolderListRow(
        name = node.name,
        subtitle = RootedScrollTexts.otherSourcesSubtitle(node.tracks.size),
        enabled = false,
        onClick = {},
    ) {}
}

/** One centred, wrapping statement in the picker's body. */
@Composable
private fun PickerStatement(text: String, modifier: Modifier = Modifier) {
    val voxDims = LocalVoxDimensions.current
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = DimWhite,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
        )
    }
}

/**
 * The picker's Pending body: the one statement that the library has not been gathered yet, and, while a scan or
 * rebuild runs, the Library's cogitating sigil through the same 300 ms crossfade the detail page's pending branch
 * uses. No action, no "empty".
 */
@Composable
private fun PickerPendingBody(rebuildPending: Boolean, modifier: Modifier = Modifier) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = RootedScrollTexts.PICKER_PENDING,
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
        )
        Crossfade(
            targetState = rebuildPending,
            animationSpec = tween(durationMillis = 300),
            label = "picker-pending-cogitating-sigil-crossfade",
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { rebuilding ->
            if (rebuilding) {
                CogitatingSigil(modifier = Modifier.fillMaxSize())
            }
        }
    }
}
