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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.FolderScopeFold
import com.voxmachinaaudio.player.data.FolderTreeBuilder
import com.voxmachinaaudio.player.data.folderBreadcrumbSegments
import com.voxmachinaaudio.player.data.resolveFolderNode
import com.voxmachinaaudio.player.ui.components.FolderListRow
import com.voxmachinaaudio.player.ui.components.FolderNavRow
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.VoxTriStateCheckbox
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Fingerprint scope picker.
 *
 * A drill-down folder browser, the same shape LibraryScreen's own
 * `FolderBrowserContent`/`FolderRow` (breadcrumb, up-chevron, per-level list)
 * establish, reused structurally here rather than rebuilt (that composable
 * is private to `LibraryScreen.kt` and entangled with song playback/
 * playlist selection-mode chrome that has nothing to do with a scope
 * picker, so this file clones its NAVIGATION shape (breadcrumb + up-chevron
 * + folder rows) and swaps the trailing chevron for a tri-state checkbox;
 * see [FolderBreadcrumb] and [VoxTriStateCheckbox] for the actually-shared
 * pieces). [FolderScopeFold] (pure) owns
 * every bit of tri-state/write-model logic; this file is display + tap
 * routing only.
 *
 * **Dumb, parameter-driven composable: SAF/nav/DAO ceremony lives at the
 * Route layer** (`FingerprintScopeRoute` in `MainActivity.kt`), matching
 * [MetadataArtworkScreen]'s own two-hop nav shape (that class's own KDoc).
 *
 * **The opaque "Other Sources" node
 * ([FolderTreeBuilder.OTHER_SOURCES_PATH]) is rendered non-excludable**, its
 * checkbox disabled and its subtitle stating plainly that it cannot be
 * scoped. [onToggleFolder] is never invoked for it (the row's `onClick` is
 * `null`); [FolderScopeFold.toggleFolderExclusion] is independently
 * defensive about this same path as a second line of defense.
 *
 * **Reused verbatim for the Discogs folder-scope** (mirroring the
 * `excluded_fingerprint_folders` mechanism). [FolderScopeFold]/
 * [FolderNode]/[FolderTreeBuilder]/[FolderBreadcrumb]/[VoxTriStateCheckbox]
 * are ALL pure/generic over `List<FolderNode>`/`Set<String>`, with no
 * fingerprint-specific coupling anywhere in the tri-state/tree engine, only
 * in this composable's own hardcoded COPY. The four trailing copy
 * parameters below (all defaulting to this screen's original AcoustID
 * strings, so the `FingerprintScopeRoute` call site is
 * unchanged) are the ENTIRE seam a second consumer needs:
 * `DiscogsFolderScopeRoute` supplies [DiscogsReviewCopy]'s own strings
 * against the SAME composable, backed by a SEPARATE
 * `excluded_discogs_folders` table (never `excluded_fingerprint_folders`,
 * a materially different scope question, the same posture the
 * `DiscogsAdmissionCandidateDao` class KDoc argues for declining to
 * reuse the fingerprint exclusion set).
 */
@Composable
fun FingerprintScopeScreen(
    tree: List<FolderNode>,
    exclusions: Set<String>,
    onToggleFolder: (path: String, checked: Boolean) -> Unit,
    onSelectAllInFolder: (path: String) -> Unit,
    onSelectNoneInFolder: (path: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    screenTitle: String = EnrichmentReviewCopy.FINGERPRINT_SCOPE_SCREEN_TITLE,
    summaryLine: (inScope: Int, total: Int) -> String = EnrichmentReviewCopy::fingerprintScopeSummaryLine,
    blocklistDisclosure: String = EnrichmentReviewCopy.FINGERPRINT_SCOPE_BLOCKLIST_DISCLOSURE,
    reincludeSweepbackDisclosure: String = EnrichmentReviewCopy.FINGERPRINT_SCOPE_REINCLUDE_SWEEPBACK_DISCLOSURE,
    /** The
     *  Other Sources opaque-node subtitle, the fifth and final hardcoded-copy seam
     *  this composable carries, parameterized so a text-lookup source can avoid
     *  "Always listened to..." wording. Defaults to the original AcoustID string so
     *  [FingerprintScopeRoute]'s own call site stays
     *  unchanged. */
    opaqueSubtitle: String = EnrichmentReviewCopy.FINGERPRINT_SCOPE_OPAQUE_SUBTITLE,
) {
    var navStack by rememberSaveable { mutableStateOf(listOf<String>()) }

    // Nav-stack resolution and breadcrumb labels are the shared, pure `data/FolderNavigation.kt`
    // helpers (extracted from this screen, behaviour-neutral).
    val currentNode = remember(tree, navStack) { resolveFolderNode(tree, navStack) }
    val displayFolders = currentNode?.subfolders ?: tree
    val atRoot = currentNode == null

    val breadcrumbSegments = remember(navStack) { folderBreadcrumbSegments(navStack) }

    val summary = remember(tree, exclusions) { FolderScopeFold.scopeSummary(tree, exclusions) }

    ReadingColumnHost(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            VoxScreenHeader(
                title = screenTitle,
                onBack = onBack,
            )

            val voxDims = LocalVoxDimensions.current

            // Live summary count: "Fingerprinting N of M folders".
            Text(
                text = summaryLine(
                    summary.inScopeFolders,
                    summary.totalFolders,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = 0.8f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
            )

            Text(
                text = blocklistDisclosure,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
            )

            // Sweep-back disclosure, placed
            // alongside the blocklist disclosure above (disclosure-and-accept
            // for FolderScopeFold's documented intermediate-ancestor residual;
            // no live per-tap signal or primitive fix is offered).
            Text(
                text = reincludeSweepbackDisclosure,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
            )

            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))

            // Navigation row: [up chevron] [breadcrumb …], the shared FolderNavRow
            // (no 40dp cap under the 48dp Canon touch-target floor).
            FolderNavRow(
                atRoot = atRoot,
                onUp = { navStack = navStack.dropLast(1) },
                segments = breadcrumbSegments,
                onRootTap = { navStack = emptyList() },
                onSegmentTap = { index -> navStack = navStack.take(index + 1) },
                upContentDescription = "Navigate up",
            )

            // Per-level select-all/none — operates on the folder currently being
            // browsed (root = the whole library when atRoot). "Here" scopes to
            // the CURRENT folder level only, not merely the visible/scrolled
            // rows — [onSelectAllInFolder]/[onSelectNoneInFolder] both route
            // through [FolderScopeFold.toggleFolderExclusion] on
            // `currentNode.path`, which folds the WHOLE subtree, not the
            // on-screen [displayFolders] page.
            if (!atRoot) {
                // Raw Text.clickable would sit
                // under the 48dp Canon touch-target floor; TextButton (the
                // same idiom LibraryScreen's own SelectionHeader
                // "Select All"/"Deselect All" pair uses) meets it.
                //
                // Overflow-strategy note per
                // `registry.L1` ("single declared overflow strategy per
                // row"): both labels are fixed static copy
                // ([EnrichmentReviewCopy.SELECT_ALL_IN_FOLDER] /
                // [EnrichmentReviewCopy.SELECT_NONE_IN_FOLDER]), never
                // runtime-length or user-supplied text, so `registry.L1`'s
                // concern (unbounded content overflowing an un-declared
                // strategy) does not apply here: no explicit `maxLines`/
                // `TextOverflow` is needed, only recorded here as a
                // deliberate declaration rather than a silent omission.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = voxDims.horizontalPadding - 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                ) {
                    TextButton(
                        onClick = { onSelectAllInFolder(currentNode!!.path) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = EnrichmentReviewCopy.SELECT_ALL_IN_FOLDER,
                            style = MaterialTheme.typography.labelSmall,
                            color = WarmWhiteAccent,
                        )
                    }
                    TextButton(
                        onClick = { onSelectNoneInFolder(currentNode!!.path) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = EnrichmentReviewCopy.SELECT_NONE_IN_FOLDER,
                            style = MaterialTheme.typography.labelSmall,
                            color = WarmWhiteAccent,
                        )
                    }
                }
                HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            }

            val listState = rememberLazyListState()
            LaunchedEffect(currentNode) { listState.scrollToItem(0) }

            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = voxDims.spacerMd),
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                items(displayFolders, key = { it.path }) { folder ->
                    val isOpaque = folder.path == FolderTreeBuilder.OTHER_SOURCES_PATH
                    val state = FolderScopeFold.stateFor(folder, exclusions)
                    ScopeFolderRow(
                        folder = folder,
                        state = state,
                        isOpaque = isOpaque,
                        opaqueSubtitle = opaqueSubtitle,
                        onCheckboxTap = if (isOpaque) null else {
                            {
                                // Convention: indeterminate/unchecked -> fully check;
                                // checked -> fully exclude (FolderScopeFold.toggleFolderExclusion
                                // KDoc — pushes exclusion down when needed).
                                onToggleFolder(folder.path, state != FolderScopeFold.CheckState.CHECKED)
                            }
                        },
                        onRowTap = { navStack = navStack + folder.path },
                    )
                }
            }
        }
    }
}

/**
 * Single folder row in the scope picker — same information shape as
 * `LibraryScreen`'s private `FolderRow` (icon, name, subtitle) with the
 * trailing chevron swapped for [VoxTriStateCheckbox] (the shared [FolderListRow],
 * lifted from this screen for the Rooted Scroll's folder picker). Tapping the row body
 * navigates into the folder (drill-down, matching the library browser);
 * tapping the checkbox toggles this folder's own scope without navigating.
 */
@Composable
private fun ScopeFolderRow(
    folder: FolderNode,
    state: FolderScopeFold.CheckState,
    isOpaque: Boolean,
    opaqueSubtitle: String,
    onCheckboxTap: (() -> Unit)?,
    onRowTap: () -> Unit,
) {
    FolderListRow(
        name = folder.name,
        subtitle = if (isOpaque) {
            // Shows its own
            // track count like every sibling row does, rather than a
            // bare fixed sentence with no size information at all.
            val trackCount = folder.tracks.size
            if (trackCount > 0) {
                "$opaqueSubtitle $trackCount track${if (trackCount == 1) "" else "s"}"
            } else {
                opaqueSubtitle
            }
        } else {
            val subfolderCount = folder.subfolders.size
            val trackCount = folder.tracks.size
            when {
                subfolderCount == 0 && trackCount == 0 -> "Empty"
                else -> buildString {
                    if (subfolderCount > 0) append("$subfolderCount subfolder${if (subfolderCount == 1) "" else "s"}")
                    if (subfolderCount > 0 && trackCount > 0) append(" · ")
                    if (trackCount > 0) append("$trackCount track${if (trackCount == 1) "" else "s"}")
                }
            }
        },
        enabled = !isOpaque,
        onClick = onRowTap,
    ) {
        VoxTriStateCheckbox(
            state = when (state) {
                FolderScopeFold.CheckState.CHECKED -> ToggleableState.On
                FolderScopeFold.CheckState.UNCHECKED -> ToggleableState.Off
                FolderScopeFold.CheckState.INDETERMINATE -> ToggleableState.Indeterminate
            },
            onClick = onCheckboxTap,
        )
    }
}
