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
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.preferences.CanonicalPreference
import com.voxmachinaaudio.player.ui.components.LazyVerticalScrollbarOverlay
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.LuxBodyDivider
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.auramiteBorderSmall
import com.voxmachinaaudio.player.ui.components.lazyVerticalScrollbar
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel

/**
 * Manage Duplicates screen.
 *
 * Anatomy (top to bottom; VoxScreenHeader + Spacer are outer Column siblings,
 * items 4–7 live in the LazyColumn inside a `Box(weight(1f).fillMaxWidth())`):
 *  1. Subscreen header: back arrow + centered `+ MANAGE DUPLICATES +`
 *     with golden lux underline.
 *  2. Canonical Preference pill row (`[Bit-depth]` `[Recency]` `[Size]`).
 *     Live re-projection on tap; no Run Dedup gating for changes.
 *  3. Three-button action stack:
 *      - **Scan** [[PlaybackViewModel.scanForDuplicates]]: rebuilds
 *        memberships from current library state and populates the
 *        duplicate-group list. Real progress callback drives the bar.
 *      - **Run Deduplication** [[PlaybackViewModel.applyDeduplication]]:
 *        flips the dedup-view toggle ON. Library hides duplicates per
 *        the canonical-copy policy. Does NOT scan or rebuild. Enabled
 *        only when not scanning, memberships exist, and duplicate groups
 *        are present — pre-Scan in-memory projector candidates do not
 *        satisfy the enable predicate.
 *      - **Reset Groupings** [[PlaybackViewModel.resetGroupings]]:
 *        sledgehammer — wipes both override tables (`user_dedup_overrides`
 *        + `song_split_override`) and rebuilds. Confirmation-gated.
 *  4. Body-level lux underline separator (visible only when groups exist).
 *     The shared `LuxBodyDivider` (ui/components/LuxBodyDivider.kt), extracted from the
 *     Sanctum and CodexAeterna copies. Uses
 *     `fillMaxWidth()` at 0.35f peak alpha — distinct from header-lux
 *     (`registry.H5`: `fillMaxWidth(0.3f)` at 0.50f alpha). See `registry.M1.1`.
 *  5. Sort chip + search field row (visible only when groups exist).
 *     Sort dropdown disabled during `running`; search field is NOT gated.
 *  6. Group list — canonical-first stable-songId order, filtered and sorted
 *     by local `searchQuery` / `sortMode` state.
 *      - **Prefer**: pin a non-canonical member as canonical (writes
 *        `user_dedup_overrides`).
 *      - **Split**: extract a member into its own singleton group
 *        (writes `song_split_override` + instant rebuild).
 *      - **Rejoin**: undo a Split (deletes the row + instant rebuild).
 *  7. `LazyVerticalScrollbarOverlay` — interactive scrollbar as Box sibling.
 *
 * The outer Column holds VoxScreenHeader + Spacer as fixed-height siblings.
 * The remaining height flows into a `Box(Modifier.weight(1f).fillMaxWidth())`
 * that hosts the LazyColumn + scrollbar overlay. `weight(1f)` is mandatory —
 * `fillMaxSize` on a non-weight Column child takes the full Column maxHeight,
 * not remaining height after siblings, producing overlap/clipping (Compose
 * layout-protocol constraint).
 *
 * Geometric Canon: structural sizing reads from [LocalVoxDimensions].
 * Sub-bucket microvalues (2dp pill inset) stay as visual sentinels.
 * Header is [VoxScreenHeader] — canonical typography + 48dp back-glyph tap target.
 *
 * Aesthetic discipline: no sigils,
 * no underlines on pills, no oversized radial blooms. The lux underline
 * beneath the title is the canonical subscreen-header element.
 *
 * Single `running` flag derived from `dedupState` gates every action
 * surface except the search field, which is read-only observation
 * (buttons, FilterChips, sort dropdown, per-row TextButtons) so a
 * long-running Scan on a massive library cannot interleave writes
 * against the in-flight rebuild on the dedup mutex.
 */
@Composable
fun ManageDuplicatesScreen(
    canonicalPreference: CanonicalPreference,
    onCanonicalPreferenceChange: (CanonicalPreference) -> Unit,
    dedupState: PlaybackViewModel.RunDedupState,
    /** Whether the dedup-view toggle is currently ON — drives whether
     *  the per-group [CANONICAL] indicator is shown. Until the Listener
     *  taps Run Deduplication, nothing is canonical from their view. */
    deduplicationActive: Boolean,
    onScan: () -> Unit,
    onRunDeduplication: () -> Unit,
    onResetGroupings: () -> Unit,
    groups: List<PlaybackViewModel.LogicalGroupRow>,
    /** True iff at least one `song_logical_membership` row exists for this
     *  install — i.e., Scan has materialized memberships at least once.
     *  Drives both the pre-Scan empty-state caption and the Run
     *  Deduplication enable-gate. Pre-Scan, the in-memory projector's
     *  groups are suppressed unconditionally so false-ready candidates
     *  cannot be shown. */
    anyMembershipsExist: Boolean,
    onOverride: (fingerprint: String, canonicalSongId: Long) -> Unit,
    onSplit: (songId: Long) -> Unit,
    onUnsplit: (songId: Long) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    var showResetConfirm by remember { mutableStateOf(false) }
    // Single source of truth for "an op is running" — gates every
    // user-actionable surface on the screen (except the search field,
    // which is read-only observation) so a long-running Scan on a
    // massive library can't be interleaved with Prefer / Split / Rejoin
    // / preference-change writes against the dedup mutex.
    val running = dedupState is PlaybackViewModel.RunDedupState.Running

    // Sort + search local state — screen-local, no ViewModel persistence.
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(DuplicateSortMode.Title) }
    var showSortDropdown by remember { mutableStateOf(false) }

    // Locale-aware collator for sort — remember-wrapped to avoid
    // per-recomposition allocation during search keystrokes.
    // Transcribed from PlaylistDetailScreen.kt:540-544 (explicit-locale form).
    val collator = remember {
        java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
    }

    // Filter-then-sort derivation. Search reduces the group list by
    // title/artist substring; sort orders the reduced result.
    val filteredSortedGroups = remember(groups, searchQuery, sortMode) {
        val filtered = if (searchQuery.isBlank()) {
            groups
        } else {
            val q = searchQuery.trim().lowercase()
            groups.filter { group ->
                val canonical = group.members.find { it.id == group.canonicalSongId }
                    ?: group.members.first()
                canonical.title.lowercase().contains(q) ||
                    canonical.artist.lowercase().contains(q)
            }
        }
        when (sortMode) {
            DuplicateSortMode.Title -> filtered.sortedWith(
                compareBy(collator) { group ->
                    val c = group.members.find { it.id == group.canonicalSongId }
                        ?: group.members.first()
                    c.title
                },
            )
            DuplicateSortMode.Artist -> filtered.sortedWith(
                compareBy(collator) { group ->
                    val c = group.members.find { it.id == group.canonicalSongId }
                        ?: group.members.first()
                    c.artist
                },
            )
        }
    }

    val listState = rememberLazyListState()
    val scrollbarGrabState: MutableState<Boolean> = remember { mutableStateOf(false) }

    // Horizontal padding lifted off the root Column so the scrollbar host
    // Box spans screen-edge to screen-edge. Per-element horizontal padding:
    // VoxScreenHeader carries its own; LazyColumn uses symmetric
    // `contentPadding(horizontal = horizontalPadding)`. The scrollbar
    // overlay floats at the true screen-right edge, OUTSIDE the content
    // margin — it never visually shifts list items off-center.
    // Mirrors PlaylistDetailScreen:342/390/559 layout.
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MatteBlack),
    ) {
        VoxScreenHeader(
            title = "MANAGE DUPLICATES",
            onBack = onBack,
            modifier = Modifier.padding(horizontal = voxDims.horizontalPadding),
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Box(weight(1f)) receives remaining height after fixed-height
        // siblings (VoxScreenHeader + Spacer). LazyColumn fills it;
        // LazyVerticalScrollbarOverlay sits as a Box sibling at CenterEnd.
        // weight(1f) is mandatory — fillMaxSize on a non-weight Column
        // child takes the full Column maxHeight, producing overlap/clipping
        // (Compose layout-protocol).
        //
        // Box is full-width — no horizontal padding here. The LazyColumn's
        // symmetric `contentPadding(horizontal = horizontalPadding)` gives
        // list content a clean margin on both sides; the scrollbar overlay
        // draws over the right margin gutter (horizontalPadding wide,
        // 20/24/28dp Compact/Regular/Large) which has no content. Scrollbar
        // footprint at the right edge is 8dp (`barWidth(4) + rightInset(4)`
        // per VoxScrollbar.kt), comfortably inside the right gutter.
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .lazyVerticalScrollbar(listState, scrollbarGrabState),
                contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding),
                verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
            ) {
                item {
                    Text(
                        "Canonical Preference",
                        style = MaterialTheme.typography.labelMedium,
                        color = DimWhite,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerXs))
                    CanonicalPreferenceRow(
                        selected = canonicalPreference,
                        onSelected = onCanonicalPreferenceChange,
                        enabled = !running,
                    )
                }

                item {
                    Spacer(modifier = Modifier.height(voxDims.spacerXs))
                    ActionRow(
                        state = dedupState,
                        anyMembershipsExist = anyMembershipsExist,
                        groups = groups,
                        onScan = onScan,
                        onRunDeduplication = onRunDeduplication,
                        onResetGroupings = { showResetConfirm = true },
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerSm))
                }

                if (!anyMembershipsExist) {
                    // Pre-Scan: suppress the in-memory projector's groups
                    // unconditionally so false-ready candidates derived from
                    // `_allSongs` fingerprint groupBy cannot reach the Listener
                    // before they have explicitly materialized memberships.
                    item {
                        Text(
                            "The Archives have not yet been searched for duplicates. Tap Scan to begin.",
                            color = DimWhite,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = voxDims.spacerLg),
                        )
                    }
                } else if (groups.isEmpty()) {
                    item {
                        Text(
                            "No duplicates have been found.",
                            color = DimWhite,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = voxDims.spacerLg),
                        )
                    }
                } else {
                    // Body-level lux underline separator between the action
                    // stack and the sort/search row: the shared registry.M1.1
                    // composable (ui/components/LuxBodyDivider.kt) - full bleed,
                    // 1 dp, peak alpha 0.35, distinct from header-lux (registry.H5).
                    item {
                        Spacer(modifier = Modifier.height(voxDims.spacerSm))
                        LuxBodyDivider()
                        Spacer(modifier = Modifier.height(voxDims.spacerSm))
                    }

                    // Sort dropdown + search field row. Sort chip disabled
                    // during `running`; search field is NOT gated (read-only
                    // observation). Layout per registry.L2 Search + sibling
                    // row zone.
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Sort dropdown — transcribed from LibraryScreen.kt:1316-1389,
                            // extended with disabled-color overrides (chip has a real
                            // disabled state here; Library's does not).
                            Box {
                                FilterChip(
                                    selected = false,
                                    onClick = { showSortDropdown = true },
                                    enabled = !running,
                                    label = {
                                        Text(
                                            text = duplicateSortLabel(sortMode),
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingIcon = {
                                        Icon(
                                            imageVector = Icons.Filled.ArrowDropDown,
                                            contentDescription = "Sort options",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = MatteBlack,
                                        labelColor = WarmWhiteAccent,
                                        iconColor = WarmWhiteAccent.copy(alpha = 0.7f),
                                        disabledContainerColor = MatteBlack,
                                        disabledLabelColor = DimWhite.copy(alpha = 0.4f),
                                    ),
                                    border = FilterChipDefaults.filterChipBorder(
                                        enabled = true,
                                        selected = false,
                                        borderColor = DimWhite.copy(alpha = 0.4f),
                                    ),
                                )
                                DropdownMenu(
                                    expanded = showSortDropdown,
                                    onDismissRequest = { showSortDropdown = false },
                                    containerColor = MatteBlack,
                                    modifier = Modifier.auramiteBorderSmall(),
                                ) {
                                    DuplicateSortMode.entries.forEach { mode ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = duplicateSortLabel(mode),
                                                    color = if (mode == sortMode) WarmWhiteAccent else SoftWhite,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (mode == sortMode) FontWeight.SemiBold else FontWeight.Normal,
                                                )
                                            },
                                            onClick = {
                                                sortMode = mode
                                                showSortDropdown = false
                                            },
                                        )
                                    }
                                }
                            }

                            // Search field — transcribed from SearchBar.kt:78.
                            // No horizontalPadding modifier — LazyColumn contentPadding
                            // supplies the symmetric horizontal margins.
                            // NOT gated by `running` (read-only observation).
                            // Border radius uses RoundedCornerShape(voxDims.spacerXs) per
                            // registry.S1 improvement over hardcoded 8.dp.
                            val interactionSource = remember { MutableInteractionSource() }
                            val isFocused by interactionSource.collectIsFocusedAsState()
                            val borderColor = if (isFocused) {
                                WarmWhiteAccent.copy(alpha = 0.3f)
                            } else {
                                DimWhite.copy(alpha = 0.12f)
                            }
                            val searchTextStyle = MaterialTheme.typography.bodySmall
                            TextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                textStyle = searchTextStyle,
                                placeholder = {
                                    Text(
                                        "Search...",
                                        color = LocalTextContrastColors.current.secondary,
                                        style = searchTextStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Filled.Search,
                                        "Search",
                                        tint = if (isFocused) WarmWhiteAccent else DimWhite,
                                    )
                                },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Icon(Icons.Filled.Close, "Clear", tint = DimWhite)
                                        }
                                    }
                                },
                                singleLine = true,
                                interactionSource = interactionSource,
                                colors = TextFieldDefaults.colors(
                                    focusedTextColor = SoftWhite,
                                    unfocusedTextColor = SoftWhite,
                                    cursorColor = WarmWhiteAccent,
                                    focusedContainerColor = Color.Transparent,
                                    unfocusedContainerColor = Color.Transparent,
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .border(1.dp, borderColor, RoundedCornerShape(voxDims.spacerXs)),
                            )
                        }
                    }

                    if (filteredSortedGroups.isEmpty()) {
                        item {
                            Text(
                                "Nothing answers this search.",
                                color = DimWhite,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = voxDims.spacerLg),
                            )
                        }
                    } else {
                        items(filteredSortedGroups, key = { it.fingerprint }) { group ->
                            LogicalGroupCard(
                                group = group,
                                deduplicationActive = deduplicationActive,
                                actionsEnabled = !running,
                                onOverride = { memberId -> onOverride(group.fingerprint, memberId) },
                                onSplit = onSplit,
                                onUnsplit = onUnsplit,
                            )
                        }
                    }
                    item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }
                }
            }
            LazyVerticalScrollbarOverlay(listState, scrollbarGrabState)
        }
    }

    if (showResetConfirm) {
        ResetGroupingsConfirmDialog(
            onConfirm = {
                showResetConfirm = false
                onResetGroupings()
            },
            onCancel = { showResetConfirm = false },
        )
    }
}

/**
 * Confirmation dialog for the Reset Groupings sledgehammer. Matches the
 * canonical confirmation-dialog pattern used elsewhere in the app
 * (`DedupePromptDialog` / `VoxDialogTitle` / AlertDialog with TextButton
 * confirm + dismiss).
 */
@Composable
private fun ResetGroupingsConfirmDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Reset groupings") },
        text = {
            Text(
                "This will return the Library to its default state. Continue?",
                color = DimWhite,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Yes", color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = SoftWhite)
            }
        },
    )
}

@Composable
private fun CanonicalPreferenceRow(
    selected: CanonicalPreference,
    onSelected: (CanonicalPreference) -> Unit,
    enabled: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    val pills = listOf(
        Triple("Bit-depth", CanonicalPreference.HighestBitDepth, selected == CanonicalPreference.HighestBitDepth),
        Triple("Recency", CanonicalPreference.MostRecent, selected == CanonicalPreference.MostRecent),
        Triple("Size", CanonicalPreference.LargestFile, selected == CanonicalPreference.LargestFile),
    )
    // Spacing follows the Geometric Canon — spacerXs (6dp Compact, 8dp
    // Regular/Large) for inter-pill gap, mirroring the DSP-screen tab
    // strip pattern. No hardcoded dp values.
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        pills.forEach { (label, value, isActive) ->
            FilterChip(
                selected = isActive,
                onClick = { onSelected(value) },
                enabled = enabled,
                label = {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Three-button action stack:
 *  - **Scan**: rebuild memberships from current library state and
 *    force the dedup-view toggle OFF.
 *  - **Run Deduplication**: flip the toggle ON. Library hides
 *    duplicates per the canonical-copy policy.
 *  - **Reset Groupings**: sledgehammer (confirmation-gated upstream).
 *
 * Layout: top row pairs Scan + Run Deduplication on a 1f / 2f weight
 * ratio so the 17-char "Run Deduplication" label fits Compact width.
 * Reset Groupings sits below as an [OutlinedButton]. The
 * LinearProgressIndicator below the row reads real progress from the
 * DAO's per-song bucketing-loop callback.
 */
@Composable
private fun ActionRow(
    state: PlaybackViewModel.RunDedupState,
    /** True iff `song_logical_membership` rows exist — i.e., Scan has
     *  materialized memberships at least once. See [ManageDuplicatesScreen]
     *  param KDoc. */
    anyMembershipsExist: Boolean,
    /** Current logical groups (from in-memory projector). Combined with
     *  [anyMembershipsExist] to gate Run Deduplication enablement. */
    groups: List<PlaybackViewModel.LogicalGroupRow>,
    onScan: () -> Unit,
    onRunDeduplication: () -> Unit,
    onResetGroupings: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val running = state is PlaybackViewModel.RunDedupState.Running
    // Rectangular button shape — Material3 default is a ~20dp-radius
    // pill; Vox screens use rectangular surfaces with light rounding.
    // Corner radius reads from `spacerXs` (6/8/10dp) so the rectangle
    // softens proportionally to the screen class.
    val rectShape = RoundedCornerShape(voxDims.spacerXs)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
        ) {
            FilledTonalButton(
                onClick = onScan,
                enabled = !running,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                    contentColor = WarmWhiteAccent,
                ),
                shape = rectShape,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    "Scan",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
            // Three-clause gate: blocked during Scan; blocked pre-Scan even
            // if in-memory projector found dupes; blocked post-Scan if no
            // duplicate groups exist.
            FilledTonalButton(
                onClick = onRunDeduplication,
                enabled = !running && anyMembershipsExist && groups.isNotEmpty(),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = WarmWhiteAccent.copy(alpha = 0.22f),
                    contentColor = WarmWhiteAccent,
                    disabledContainerColor = Color(0xFF1A1A1A),
                    disabledContentColor = DimWhite.copy(alpha = 0.3f),
                ),
                shape = rectShape,
                modifier = Modifier.weight(2f),
            ) {
                Text(
                    "Run Deduplication",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // Reset is gated during a running op (the sledgehammer wipes the
        // override tables AND rebuilds memberships under the same Mutex
        // — interleaving with an in-flight Scan would queue back-to-back
        // rebuilds for no benefit). Explicit disabled colors so the
        // button doesn't visually evaporate on dark-theme OutlinedButton.
        OutlinedButton(
            onClick = onResetGroupings,
            enabled = !running,
            shape = rectShape,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "Reset Groupings",
                color = if (running) DimWhite.copy(alpha = 0.4f) else SoftWhite,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (running) {
            val r = state as PlaybackViewModel.RunDedupState.Running
            val progress = if (r.total > 0) r.current.toFloat() / r.total.toFloat() else 0f
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                color = WarmWhiteAccent,
                trackColor = DimWhite.copy(alpha = 0.20f),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun LogicalGroupCard(
    group: PlaybackViewModel.LogicalGroupRow,
    /** When true, the canonical member is highlighted with a [CANONICAL]
     *  marker. When false, no canonical is declared from the user's view —
     *  Override is still selectable (user can pre-stage their choice). */
    deduplicationActive: Boolean,
    /** Whether per-row Prefer / Split / Rejoin actions are tappable.
     *  Gated off during a running Scan to prevent writes from queuing
     *  against the in-flight rebuild on the dedup mutex. */
    actionsEnabled: Boolean,
    onOverride: (memberSongId: Long) -> Unit,
    onSplit: (memberSongId: Long) -> Unit,
    onUnsplit: (memberSongId: Long) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SoftWhite.copy(alpha = 0.05f), RoundedCornerShape(voxDims.spacerXs))
            .padding(voxDims.spacerSm),
    ) {
        // Group header — title + artist, centered. Anchored on the
        // canonical member (members are in stable songId order, so
        // members.first() is no longer guaranteed canonical). All members
        // share title/artist/album by fingerprint construction, so the
        // members.first() fallback is also correct.
        val titleSong = group.members.find { it.id == group.canonicalSongId }
            ?: group.members.first()
        Text(
            titleSong.title,
            style = MaterialTheme.typography.titleSmall,
            color = WarmWhiteAccent,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            titleSong.artist,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        for (member in group.members) {
            val isSplit = member.id in group.splitMemberIds
            val isCanonical = member.id == group.canonicalSongId
            // Three rendering modes per row:
            //  - Split-marked: amber [SPLIT] marker + [Rejoin] action.
            //    Suppresses Prefer/Split/CANONICAL — the song is outside
            //    the dupe pool until rejoined.
            //  - Canonical (and dedup active): gold [CANONICAL] marker
            //    + [Split] action. No Prefer (already preferred).
            //  - Normal: [Prefer] + [Split] actions. No marker.
            // Surface the gold [CANONICAL] marker whenever the user has
            // explicitly pinned a canonical via Prefer (canonicalExplicit),
            // OR when the dedup-view toggle is on (policy-resolved
            // canonical). Pre-Run-Dedup with no Prefer yet → no marker.
            val showCanonical = !isSplit && isCanonical &&
                (group.isCanonicalExplicit || deduplicationActive)
            val showPrefer = !isSplit && !showCanonical
            val showSplit = !isSplit
            MemberRow(
                song = member,
                showCanonicalMarker = showCanonical,
                showSplitMarker = isSplit,
                actionsEnabled = actionsEnabled,
                onPrefer = if (showPrefer) { { onOverride(member.id) } } else null,
                onSplit = if (showSplit) { { onSplit(member.id) } } else null,
                onRejoin = if (isSplit) { { onUnsplit(member.id) } } else null,
            )
        }
    }
}

@Composable
private fun MemberRow(
    song: Song,
    /** Show the gold [CANONICAL] pill — only when deduplication is
     *  active, this row is the canonical member, and the row is NOT
     *  split-marked. */
    showCanonicalMarker: Boolean,
    /** Show the amber [SPLIT] pill — when the user has marked this
     *  song as split (a `song_split_override` row exists). Mutually
     *  exclusive with [showCanonicalMarker]. */
    showSplitMarker: Boolean,
    /** Whether the action TextButtons are tappable. Gated off during a
     *  running Scan. */
    actionsEnabled: Boolean,
    /** Tap handler for [Prefer] — null when the row is canonical or
     *  split-marked. */
    onPrefer: (() -> Unit)?,
    /** Tap handler for [Split] — null when the row is already split. */
    onSplit: (() -> Unit)?,
    /** Tap handler for [Rejoin] — non-null only when split-marked. */
    onRejoin: (() -> Unit)?,
) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Marker pill — at most one is visible per row by construction.
        // Corner radius: spacerXs (6/8/10dp). 2dp vertical inset is a
        // visual sentinel.
        if (showCanonicalMarker) {
            MarkerPill(label = "CANONICAL", color = WarmWhiteAccent)
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
        } else if (showSplitMarker) {
            MarkerPill(label = "SPLIT", color = WarningAmber)
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
        }
        Column(modifier = Modifier.weight(1f)) {
            val tail = song.fileName.ifBlank { song.uri.substringAfterLast('/') }
            val sizeStr = song.fileSize?.let { formatBytes(it) } ?: "—"
            val bdStr = song.bitDepth?.let { "${it}-bit" } ?: "—"
            // Filename color follows the row's marker tone. Split-marked
            // rows desaturate to DimWhite to read as "removed from pool."
            val tailColor = when {
                showCanonicalMarker -> WarmWhiteAccent
                showSplitMarker -> DimWhite
                else -> SoftWhite
            }
            Text(
                tail,
                style = MaterialTheme.typography.bodySmall,
                color = tailColor,
                maxLines = 1,
                // Middle-ellipsis, not tail: on a dedup row the discriminator
                // between near-identical copies lives at the filename tail
                // (extension, quality tags like [24-96] / [V0]). Tail-truncation
                // would elide exactly what tells the copies apart; head+tail
                // keeps both ends visible. Header title/artist stay tail-ellipsis.
                overflow = TextOverflow.MiddleEllipsis,
            )
            Text(
                "$sizeStr  ·  $bdStr",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }
        // Action color desaturates to DimWhite when disabled so the
        // gating reads visually rather than just on the tap.
        val preferColor = if (actionsEnabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f)
        val splitColor = if (actionsEnabled) WarningAmber else DimWhite.copy(alpha = 0.4f)
        val rejoinColor = if (actionsEnabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f)
        if (onPrefer != null) {
            TextButton(onClick = onPrefer, enabled = actionsEnabled) {
                Text("Prefer", color = preferColor, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (onSplit != null) {
            TextButton(onClick = onSplit, enabled = actionsEnabled) {
                Text("Split", color = splitColor, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (onRejoin != null) {
            TextButton(onClick = onRejoin, enabled = actionsEnabled) {
                Text("Rejoin", color = rejoinColor, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** Screen-local sort modes for the duplicate group list. */
private enum class DuplicateSortMode { Title, Artist }

private fun duplicateSortLabel(mode: DuplicateSortMode): String = when (mode) {
    DuplicateSortMode.Title -> "Title"
    DuplicateSortMode.Artist -> "Artist"
}

private fun formatBytes(b: Long): String {
    if (b <= 0) return "—"
    val mb = b.toDouble() / (1024.0 * 1024.0)
    return when {
        mb >= 1024.0 -> "%.2f GB".format(mb / 1024.0)
        mb >= 1.0 -> "%.1f MB".format(mb)
        else -> "%d KB".format(b / 1024)
    }
}
