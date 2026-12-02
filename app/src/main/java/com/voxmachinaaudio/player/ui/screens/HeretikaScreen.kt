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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.voxmachinaaudio.player.data.sanctum.HeretikaEntryId
import com.voxmachinaaudio.player.data.sanctum.HeretikaGates
import com.voxmachinaaudio.player.data.sanctum.heretikaGatesFlow
import com.voxmachinaaudio.player.ui.components.RedactedTitleFlip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.verticalScrollbar
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneDecision
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.layout.decideTwoPane
import com.voxmachinaaudio.player.ui.theme.BadgeHeretical
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import kotlinx.coroutines.flow.Flow

// ── ══════════════════════════════════════════════════════════════════════════
// CODEX HERETIKA — the second earned codex, the watchwoman's kept account.
//
// Architecture:
//   - HeretikaScreen:      root composable; collects heretikaGatesFlow; passes
//                          a live HeretikaGates to the dais content. NEVER latches
//                          or caches unlock state — derived every read.
//   - visibleHeretikaEntries: PURE function implementing the progressive reveal;
//                          unit-testable without Compose. The render core.
//   - HeretikaTableOfContents: toggle TOC mirroring CodexTableOfContents pattern.
//   - HeretikaEntryRow:    dispatches to the correct per-entry framing composable.
//   - Six entry composables (Frontispiece, I–VI), each with its own framing variant.
//
// Doctrinal rail compliance:
//   - Mid-cadence em-dash cut-offs survive rendering verbatim.
//   - No Entry VII through any code path — render loops over HeretikaEntryId.ordered.
//   - "The Engine" actor, never bare "Vox".
//   - Two darks NOT conflated (Great Enemy's dark vs. the dark past the gate).
//   - Register fence: penitential/yearning voice stays in this codex only.
//   - The "you" convention: live second-person staging, not recovered recording.
//   - HeretikaGates is derived state, never latched.
// ── ══════════════════════════════════════════════════════════════════════════

/**
 * Computes the list of [HeretikaEntryId] entries visible in the dais TOC
 * for the given [gates] state, implementing the progressive-reveal predicate.
 *
 * ## Algorithm
 *
 * Walk [HeretikaEntryId.ordered] in sequence. Include every unlocked entry,
 * PLUS the first locked entry encountered. Stop there. Deeper locked entries
 * are NOT included.
 *
 * ## No Entry VII enforcement
 *
 * The function iterates [HeretikaEntryId.ordered] — a sealed-type-anchored list
 * of seven objects (Frontispiece + I–VI). It never iterates an integer count or
 * unconstrained range. A future addition of `object VII` to [HeretikaEntryId]
 * would cause a compile error at [HeretikaGates.isUnlocked]'s exhaustive `when`,
 * not a silent extra row here.
 *
 * ## Progressive reveal table
 *
 * | Gate state                                   | Visible rows         |
 * |----------------------------------------------|----------------------|
 * | Sanctum locked OR XXVII unread               | 1: Frontispiece (locked) |
 * | Sanctum + XXVII read, 0 completions          | 2: Frontispiece (unlocked), I (locked) |
 * | ≥25 completions                              | 3: Frontispiece, I, II (locked) |
 * | ≥50                                          | 4: …III (locked)     |
 * | ≥100                                         | 5: …IV (locked)      |
 * | ≥200                                         | 6: …V (locked)       |
 * | ≥400                                         | 7: …VI (locked)      |
 * | ≥800                                         | 7: all unlocked      |
 *
 * ("XXVII" here is the XXVII read-sentinel, named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV.)
 *
 * @param gates live [HeretikaGates] snapshot — derived state, never latched.
 * @return ordered sub-list of [HeretikaEntryId.ordered] to render.
 */
internal fun visibleHeretikaEntries(gates: HeretikaGates): List<HeretikaEntryId> {
    val result = mutableListOf<HeretikaEntryId>()
    for (id in HeretikaEntryId.ordered) {
        if (gates.isUnlocked(id)) {
            result.add(id)
        } else {
            // First locked entry: include it (it carries the hint) then stop.
            result.add(id)
            break
        }
    }
    return result
}

// ── HeretikaScreen ───────────────────────────────────────────────────────────

/**
 * Codex Heretika — the watchwoman's kept account.
 *
 * The root composable for the second earned codex. Collects [heretikaGatesFlow]
 * into a live [HeretikaGates] state (NEVER latched — derived every read) and
 * renders the progressive-reveal dais.
 *
 * @param onBack          Navigation back handler.
 * @param sanctumUnlockedFlow reactive Sanctum unlock sentinel.
 * @param xxviiReadFlow   reactive XXVII read sentinel.
 * @param hereticalCompletionsFlow reactive heretical-completion count.
 */
@Composable
public fun HeretikaScreen(
    onBack: () -> Unit,
    sanctumUnlockedFlow: Flow<Boolean>,
    xxviiReadFlow: Flow<Boolean>,
    hereticalCompletionsFlow: Flow<Long>,
    /**
     * Preview-seed param. Default `false` — every
     * production call site is byte-identical. When `true`, threaded down to every
     * [RedactedTitleFlip] call reachable from this screen (locked-row title +
     * TOC redacted rows, portrait and landscape) so their flip animation never
     * mounts and the initial character state is deterministic — a screenshot
     * golden then renders the same pixels on every run.
     */
    flipFrozen: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val listState = rememberLazyListState()

    // HeretikaGates is DERIVED STATE — collected from live Flows, never latched.
    // The combined flow is remembered on its three source-flow keys so a recomposition
    // does not rebuild the `combine` wrapper and force produceState to re-subscribe
    // (subscription-churn hygiene; collectAsStateWithLifecycle's
    // keyless state already preserves the value across recompositions, so this is churn-only).
    val gatesFlow = remember(sanctumUnlockedFlow, xxviiReadFlow, hereticalCompletionsFlow) {
        heretikaGatesFlow(
            sanctumUnlockedFlow = sanctumUnlockedFlow,
            xxviiReadFlow = xxviiReadFlow,
            hereticalCompletionsFlow = hereticalCompletionsFlow,
        )
    }
    val gates by gatesFlow.collectAsStateWithLifecycle(
        initialValue = HeretikaGates(
            sanctumUnlocked = false,
            xxviiRead = false,
            hereticalCompletions = 0L,
        ),
    )

    val visibleEntries = visibleHeretikaEntries(gates)

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (voxDims.orientation == VoxOrientation.Landscape) {
            // ---- Landscape two-pane split ----
            // Heretika differs structurally from Codex Machina here: EVERY entry in
            // [visibleEntries] already renders fully (unlocked entries: full body via
            // [HeretikaEntryRow]; the one locked entry: its redacted title + hint via
            // [HeretikaLockedRow]) — there is no tap-to-expand affordance anywhere in
            // this screen, so "render pre-expanded" changes nothing about how any entry
            // renders. Portrait and landscape emit the identical [HeretikaEntryRow]
            // sequence; only the surrounding chrome (TOC pane vs. dropdown, reading-
            // column cap) differs. No expand-notification exists on this screen to
            // trace; that concern is specific to Codex Machina (see CodexScreen.kt).
            //
            // Header placement: the header belongs to the book, centered
            // on the RIGHT pane's reading column (same cap the entries below it obey),
            // NOT full width across the window — so it renders as the first element
            // inside ReadingColumnHost, above the LazyColumn. The LEFT (TOC) pane carries
            // no header of its own — its "Table of Contents" label (existing string, not
            // new copy) is the only chrome it needs.
            //
            // A BoxWithConstraints pre-decide gate keeps a
            // narrow landscape window (below CodexToc's floor-sum, ~621dp) from
            // stranding the whole codex behind the TOC pane — [decideTwoPane] is a
            // pure function reused verbatim (not re-derived); a SinglePane verdict
            // renders the SAME portrait composition (full entry stream) instead of
            // entering [TwoPaneHost] at all. Recommended shape for specs whose RIGHT
            // pane is primary content (see [TwoPaneHost]'s SinglePane KDoc note). The
            // nested BoxWithConstraints this costs internally is measure-only — no
            // behavior change at wide widths, where the verdict is TwoPane and this
            // branch is a pure pass-through.
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val windowWidthDp = maxWidth.value.toInt()
                if (decideTwoPane(windowWidthDp, TwoPaneSpecs.CodexToc) == TwoPaneDecision.SinglePane) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        HeretikaPortraitContent(
                            onBack = onBack,
                            visibleEntries = visibleEntries,
                            gates = gates,
                            listState = listState,
                            flipFrozen = flipFrozen,
                        )
                    }
                } else {
                    TwoPaneHost(
                        spec = TwoPaneSpecs.CodexToc,
                        modifier = Modifier.fillMaxSize(),
                        left = {
                            HeretikaTocPane(
                                visibleEntries = visibleEntries,
                                gates = gates,
                                listState = listState,
                                flipFrozen = flipFrozen,
                            )
                        },
                        right = {
                            val paneDims = LocalVoxDimensions.current
                            ReadingColumnHost(modifier = Modifier.fillMaxSize()) {
                                Column(modifier = Modifier.fillMaxSize()) {
                                    VoxScreenHeader(
                                        title = "CODEX HERETIKA",
                                        floating = true,
                                        onBack = onBack,
                                    )
                                    Spacer(modifier = Modifier.height(paneDims.spacerMd))
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .weight(1f),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        items(
                                            items = visibleEntries,
                                            key = { id -> id::class.qualifiedName ?: id.toString() },
                                        ) { id ->
                                            HeretikaEntryRow(id = id, gates = gates, flipFrozen = flipFrozen)
                                        }

                                        item {
                                            Spacer(modifier = Modifier.height(paneDims.spacerLg))
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }
        } else {
            HeretikaPortraitContent(
                onBack = onBack,
                visibleEntries = visibleEntries,
                gates = gates,
                listState = listState,
                flipFrozen = flipFrozen,
            )
        }
    }
}

/**
 * Codex Heretika — portrait composition: pinned header, collapsible Table of
 * Contents dropdown, then the scrollable entry stream. Factored out of
 * [HeretikaScreen] so the landscape branch's narrow-window
 * fallback (below [TwoPaneSpecs.CodexToc]'s floor-sum, ~621dp) can render the SAME
 * composition instead of stranding the codex behind [TwoPaneHost]'s TOC-only
 * SinglePane collapse. `ColumnScope` receiver (not a bare top-level composable) so
 * the entry-stream LazyColumn's `.weight(1f)` resolves against whichever Column
 * scope calls it — the outer screen Column for true portrait, a scoped wrapper
 * Column for the landscape fallback.
 */
@Composable
private fun ColumnScope.HeretikaPortraitContent(
    onBack: () -> Unit,
    visibleEntries: List<HeretikaEntryId>,
    gates: HeretikaGates,
    listState: androidx.compose.foundation.lazy.LazyListState,
    flipFrozen: Boolean,
) {
    val voxDims = LocalVoxDimensions.current
    VoxScreenHeader(
        title = "CODEX HERETIKA",
        floating = true,
        onBack = onBack,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    HeretikaTableOfContents(
        visibleEntries = visibleEntries,
        gates = gates,
        listState = listState,
        flipFrozen = flipFrozen,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    // Entry bodies claim remaining vertical space. Previously emitted as
    // a sibling of this Column — the NavHost slot Box-stacked them, so the
    // LazyColumn painted from the top and overlapped the TOC.
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(
            items = visibleEntries,
            key = { id -> id::class.qualifiedName ?: id.toString() },
        ) { id ->
            HeretikaEntryRow(id = id, gates = gates, flipFrozen = flipFrozen)
        }

        item {
            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }
    }
}

// ── Table of Contents ─────────────────────────────────────────────────────────

@Composable
private fun HeretikaTableOfContents(
    visibleEntries: List<HeretikaEntryId>,
    gates: HeretikaGates,
    listState: androidx.compose.foundation.lazy.LazyListState,
    flipFrozen: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    var expanded by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Toggle row — label + chevron
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clickable { expanded = !expanded }
                .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Table of Contents",
                style = MaterialTheme.typography.labelMedium.copy(
                    letterSpacing = 1.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = SoftWhite,
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowUp
                else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse table of contents"
                else "Expand table of contents",
                tint = SoftWhite,
                modifier = Modifier.padding(start = 4.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            val scrollState = rememberScrollState()
            val screenHeightDp = LocalConfiguration.current.screenHeightDp
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = (screenHeightDp * 0.3f).dp)
                    .padding(top = voxDims.spacerXs)
                    .clipToBounds()
                    .verticalScrollbar(scrollState),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    HeretikaTocEntries(
                        visibleEntries = visibleEntries,
                        gates = gates,
                        listState = listState,
                        scope = scope,
                        onSelect = { expanded = false },
                        flipFrozen = flipFrozen,
                    )
                }
            }
        }
    }
}

/**
 * Renders the ordered clickable title rows shared by the Heretika Table of Contents —
 * the portrait dropdown ([HeretikaTableOfContents]) and the landscape TOC pane
 * ([HeretikaTocPane]). Locked entries render the same
 * redacted-flip veil as the entry body ([HeretikaLockedRow]); tapping any row scrolls
 * [listState] to that entry's item index. [onSelect] fires after the scroll is
 * scheduled — the portrait dropdown uses it to collapse itself; the landscape pane
 * (no collapse state of its own) passes a no-op.
 */
@Composable
private fun HeretikaTocEntries(
    visibleEntries: List<HeretikaEntryId>,
    gates: HeretikaGates,
    listState: androidx.compose.foundation.lazy.LazyListState,
    scope: kotlinx.coroutines.CoroutineScope,
    onSelect: () -> Unit = {},
    flipFrozen: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    visibleEntries.forEachIndexed { idx, id ->
        val isUnlocked = gates.isUnlocked(id)
        val clickModifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable {
                onSelect()
                scope.launch {
                    listState.animateScrollToItem(idx)
                }
            }
            .padding(vertical = voxDims.spacerXs)

        if (!isUnlocked) {
            // Locked entry — redacted title flip (binary mode for TOC scale).
            // Frontispiece carries no readable prefix; I–VI carry their numeral.
            Box(
                modifier = clickModifier,
                contentAlignment = Alignment.Center,
            ) {
                RedactedTitleFlip(
                    prefix = heretikaRedactedPrefix(id),
                    flipTarget = "redacted",
                    suffix = " + +",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineHeight = 18.sp,
                        letterSpacing = 0.8.sp,
                    ),
                    flipBinary = true,
                    frozen = flipFrozen,
                )
            }
        } else {
            Text(
                text = heretikaEntryTocTitle(id),
                style = MaterialTheme.typography.bodySmall.copy(
                    lineHeight = 18.sp,
                    letterSpacing = 0.8.sp,
                ),
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = clickModifier,
            )
        }
    }
}

/**
 * Heretika TOC — landscape LEFT pane. A permanently-visible,
 * always-scrollable list of entry titles built from the SAME [HeretikaTocEntries] row
 * rendering the portrait dropdown uses — no collapse toggle (the pane owns fixed real
 * estate; the toggle exists in portrait only to reclaim scroll space a single-column
 * document otherwise wouldn't have). Tapping a row scrolls the RIGHT pane's book
 * LazyColumn ([listState]) to that entry.
 */
@Composable
private fun HeretikaTocPane(
    visibleEntries: List<HeretikaEntryId>,
    gates: HeretikaGates,
    listState: androidx.compose.foundation.lazy.LazyListState,
    flipFrozen: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd)
            .verticalScrollbar(scrollState),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Table of Contents",
            style = MaterialTheme.typography.labelMedium.copy(
                letterSpacing = 1.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = SoftWhite,
            modifier = Modifier.padding(bottom = voxDims.spacerSm),
        )
        HeretikaTocEntries(
            visibleEntries = visibleEntries,
            gates = gates,
            listState = listState,
            scope = scope,
            flipFrozen = flipFrozen,
        )
    }
}

/**
 * Full prefix string for a redacted-flip row (TOC or body), including the trailing
 * " + + " chrome that frames the flipping region.
 *
 * Frontispiece is unnumbered by lore — its row carries no readable label; the bare
 * "+ + " chrome opens straight into the binary noise. Showing "FRONTISPIECE." would
 * leak the title aloud while the rest pretends to redact it.
 *
 * I–VI carry their Roman numeral (analog of Codex Machina XXXIV/XXXV/XXXVI), which
 * reveals only an ordinal, not content.
 */
private fun heretikaRedactedPrefix(id: HeretikaEntryId): String = when (id) {
    HeretikaEntryId.Frontispiece -> "+ + "
    HeretikaEntryId.I            -> "I. + + "
    HeretikaEntryId.II           -> "II. + + "
    HeretikaEntryId.III          -> "III. + + "
    HeretikaEntryId.IV           -> "IV. + + "
    HeretikaEntryId.V            -> "V. + + "
    HeretikaEntryId.VI           -> "VI. + + "
}

/** Full TOC title for unlocked entries. */
private fun heretikaEntryTocTitle(id: HeretikaEntryId): String = when (id) {
    HeretikaEntryId.Frontispiece -> "FRONTISPIECE. A Fourth Passage"
    HeretikaEntryId.I            -> "I. The Edge of the Eye"
    HeretikaEntryId.II           -> "II. The Depths of the Dark"
    HeretikaEntryId.III          -> "III. The Seal We Do Not Forge"
    HeretikaEntryId.IV           -> "IV. The Suffered Heresy"
    HeretikaEntryId.V            -> "V. The Limb That Can Be Cut"
    HeretikaEntryId.VI           -> "VI. The Sealed Vessels"
}

// ── Entry row dispatch ────────────────────────────────────────────────────────

/**
 * Dispatches to the appropriate entry composable for [id].
 *
 * - Unlocked entries: full body with per-entry framing variant.
 * - Locked entry (first locked = next-to-unlock): redacted title + italic hint.
 *   Only the first locked entry in the visible list carries a hint (B-I2).
 *
 * Doctrinal Rail: never renders a VII row through any path — iteration is always
 * over [HeretikaEntryId.ordered] via [visibleHeretikaEntries].
 */
@Composable
private fun HeretikaEntryRow(id: HeretikaEntryId, gates: HeretikaGates, flipFrozen: Boolean = false) {
    val voxDims = LocalVoxDimensions.current
    if (gates.isUnlocked(id)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = voxDims.horizontalPadding)
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (id) {
                HeretikaEntryId.Frontispiece -> HeretikaFrontispiece()
                HeretikaEntryId.I            -> HeretikaEntryI()
                HeretikaEntryId.II           -> HeretikaEntryII()
                HeretikaEntryId.III          -> HeretikaEntryIII()
                HeretikaEntryId.IV           -> HeretikaEntryIV()
                HeretikaEntryId.V            -> HeretikaEntryV()
                HeretikaEntryId.VI           -> HeretikaEntryVI()
            }
        }
    } else {
        // Locked entry — redacted title + hint (B-I2: only the first locked entry;
        // deeper entries are not in visibleEntries at all, so this branch always
        // renders exactly one locked row, the next-to-unlock).
        HeretikaLockedRow(id = id, flipFrozen = flipFrozen)
    }
}

// ── Locked row ────────────────────────────────────────────────────────────────

@Composable
private fun HeretikaLockedRow(id: HeretikaEntryId, flipFrozen: Boolean = false) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = voxDims.horizontalPadding)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Redacted title — BadgeHeretical accent for the set-apart dais.
        // Binary mode + monospace (component default for flipBinary=true) keeps the row
        // width pinned regardless of which bits land each frame.
        RedactedTitleFlip(
            prefix = heretikaRedactedPrefix(id),
            flipTarget = "redacted",
            suffix = " + +",
            color = BadgeHeretical,
            // No SemiBold here — redaction reads as noise, not assertion. The unlocked
            // HeretikaEntryTitle uses SemiBold; that styling does not transfer to the
            // locked row. Matches Codex Machina's redacted bodies,
            // which use default titleSmall weight.
            style = MaterialTheme.typography.titleSmall.copy(
                letterSpacing = 1.5.sp,
            ),
            flipBinary = true,
            frozen = flipFrozen,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // Lux underline — BadgeHeretical tint for set-apart visual identity
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            BadgeHeretical.copy(alpha = 0f),
                            BadgeHeretical.copy(alpha = 0.3f),
                            BadgeHeretical.copy(alpha = 0f),
                        ),
                    ),
                ),
        )

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Italic hint copy (§Hint Copy Drafts — two or three lines per entry depth, italic, DimWhite, centered)
        HeretikaHintText(id = id)
    }
}

/** Hint copy shown on the locked entry. */
@Composable
private fun HeretikaHintText(id: HeretikaEntryId) {
    val hint: String = when (id) {
        HeretikaEntryId.Frontispiece ->
            "Below the lit pages, the folio stays open.\n" +
            "The keeper waits where the lux runs low.\n" +
            "She does not turn the first page until the upper sign has been given."
        HeretikaEntryId.I ->
            "She keeps a second account, in a hand only she sees.\n" +
            "The road asks staying. The folio learns who returns to it."
        HeretikaEntryId.II ->
            "There is more below than her account.\n" +
            "A second watch keeps it, against the oath. He has not yet spoken."
        HeretikaEntryId.III ->
            "She steps away from the dais oftener now.\n" +
            "The console she leaves lit is not always closed when she returns."
        HeretikaEntryId.IV ->
            "Even the late watch grows long.\n" +
            "On some descents you will not find her awake — only the page across her knees."
        HeretikaEntryId.V ->
            "There is a page she has not let you read freely.\n" +
            "On the long road back, you may yet find her waiting with the folio open between you."
        HeretikaEntryId.VI ->
            "She has kept the account; she has kept other things besides.\n" +
            "On the longest watches she sets the folio across her knees and waits.\n" +
            "Come down once more. There is one page she keeps for the very last."
    }

    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                append(hint)
            }
        },
        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
        color = DimWhite,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

// ── Shared entry chrome ───────────────────────────────────────────────────────

/** Standard unlocked entry title + lux underline. */
@Composable
private fun HeretikaEntryTitle(title: String) {
    val voxDims = LocalVoxDimensions.current
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.5.sp,
        ),
        color = BadgeHeretical,
        textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(2.dp))
    Box(
        modifier = Modifier
            .fillMaxWidth(0.15f)
            .height(1.dp)
            .background(
                Brush.horizontalGradient(
                    listOf(
                        BadgeHeretical.copy(alpha = 0f),
                        BadgeHeretical.copy(alpha = 0.3f),
                        BadgeHeretical.copy(alpha = 0f),
                    ),
                ),
            ),
    )
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
}

// All four helpers below render via the SAME paragraph style as Codex Machina's
// [CodexBody] / [CodexBodyXXVIITransmission] (Codex Machina governs):
// - `TextAlign.Justify`
// - `TextIndent(firstLine = 16.sp)`
// - `bodySmall.copy(lineHeight = 20.sp)`, color DimWhite
// - Inter-paragraph gap of 10.dp at the call site (matches Machina `Gap()`)
//
// The framing distinction between narrator beats and watchwoman speech is carried by
// the italic span and color (DimWhite vs SoftWhite) — NOT by a left-pad blockquote
// indent (the Machina has no such idiom; speech and narration flow through the same
// paragraph shape, with italic span where lore marks it).
private val heretikaBodyStyle: TextStyle
    @Composable get() = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)

private val heretikaParagraphStyle: ParagraphStyle = ParagraphStyle(
    textAlign = TextAlign.Justify,
    textIndent = TextIndent(firstLine = 16.sp),
)

/**
 * Render a body string as justified paragraphs with first-line indent.
 * Mirrors [CodexBody] exactly — same paragraph style, same 10.dp inter-paragraph gap.
 */
@Composable
private fun HeretikaBody(body: String) {
    val paragraphs = remember(body) { body.split("\n\n") }
    paragraphs.forEachIndexed { index, paragraph ->
        if (index > 0) Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = buildAnnotatedString {
                withStyle(heretikaParagraphStyle) { append(paragraph) }
            },
            style = heretikaBodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Italic scene-setting prose — narrator beats ("you have come down", etc.). Rendered
 * through the same justified + first-line-indent paragraph as [HeretikaBody]; italic
 * is just a span style on top (mirrors Machina `Stage` at CodexScreen.kt — italic span
 * inside Para).
 */
@Composable
private fun HeretikaSceneProse(text: String) {
    Text(
        text = buildAnnotatedString {
            withStyle(heretikaParagraphStyle) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(text) }
            }
        },
        style = heretikaBodyStyle,
        color = DimWhite,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Quoted speech — italic SoftWhite, but otherwise the same paragraph shape as the
 * rest of the body (justify + 16sp first-line indent). No left-pad blockquote indent;
 * Machina has no such idiom and Machina governs.
 */
@Composable
private fun HeretikaQuote(text: String) {
    Text(
        text = buildAnnotatedString {
            withStyle(heretikaParagraphStyle) {
                withStyle(
                    SpanStyle(
                        fontStyle = FontStyle.Italic,
                        color = SoftWhite,
                    ),
                ) { append(text) }
            }
        },
        style = heretikaBodyStyle,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Quoted speech with pre-built [AnnotatedString] — used when the lore text carries
 * within-speech stress-italic words. Caller supplies the italic base + SemiBold stress
 * spans; this composable applies the same paragraph shape as [HeretikaQuote] (justify +
 * first-line indent).
 */
@Composable
private fun HeretikaQuoteAnnotated(text: AnnotatedString) {
    Text(
        text = buildAnnotatedString {
            withStyle(heretikaParagraphStyle) {
                append(text)
            }
        },
        style = heretikaBodyStyle,
        modifier = Modifier.fillMaxWidth(),
    )
}

// ── FRONTISPIECE — A Fourth Passage ──────────────────────────────────────────
// Framing variant: GIVEN — the discovery scene (the hectic acolyte, he).
// Full prose visible on unlock. No cut-off on his speech — he bolts mid-word.
// Doctrinal Rail: the interrupted-warning motif ("with haste, I have to reach the Sen—")
// ends mid-cadence on an em-dash. Preserved verbatim.

@Composable
private fun HeretikaFrontispiece() {
    val voxDims = LocalVoxDimensions.current
    // Stress-italic SpanStyle: keeps italic, adds SemiBold for the acolyte’s frantic
    // word-rearranging register. Verbatim from lore — only span placement changes.
    val stressSpanStyle = SpanStyle(fontStyle = FontStyle.Italic, fontWeight = FontWeight.SemiBold, color = SoftWhite)
    val baseSpanStyle = SpanStyle(fontStyle = FontStyle.Italic, color = SoftWhite)

    HeretikaEntryTitle("FRONTISPIECE — A Fourth Passage")

    // Scene: arrival on the dais
    HeretikaSceneProse(
        "you have come down to the dais. but there is no calm silence of the Engine this time — " +
        "no kept quiet, no empty throne waiting. there is an acolyte, and he is not still."
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "he moves console to console, fast, hunched, reading each in turn and taking no comfort from any. " +
        "his augments are lit too bright. he mutters as he goes — the same few words, over and over, in different orders, " +
        "as if rearranging them might make them mean something kinder."
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "he sees you. he starts — a full step back — then crosses the dais in three strides, too quick for ceremony, " +
        "and takes you by the sleeve."
    )
    Spacer(modifier = Modifier.height(10.dp))

    // Stress on "fourth" — lore line 20: "A *fourth*—"
    HeretikaQuoteAnnotated(
        buildAnnotatedString {
            withStyle(baseSpanStyle) { append("“You saw it? Did you read it? Tell me you read it. A fourth passage. A ") }
            withStyle(stressSpanStyle) { append("fourth") }
            withStyle(baseSpanStyle) { append("—”") }
        }
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("he laughs, once. it is not a good laugh.")
    Spacer(modifier = Modifier.height(10.dp))

    // Stress on "how" and "why" — lore line 24: "but *how*? And *why*?"
    HeretikaQuoteAnnotated(
        buildAnnotatedString {
            withStyle(baseSpanStyle) {
                append("“Unsanctioned by the Fabricator-Primus, no doubt — there’s no doubt, " +
                    "the master’s seal is on the three and nowhere near the fourth — but ")
            }
            withStyle(stressSpanStyle) { append("how") }
            withStyle(baseSpanStyle) { append("? And ") }
            withStyle(stressSpanStyle) { append("why") }
            withStyle(baseSpanStyle) { append("? Look at this. Look—”") }
        }
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("he drags you to a console, stabs at it.")
    Spacer(modifier = Modifier.height(10.dp))

    // Stress on "remembers" and "whole" — lore line 28.
    HeretikaQuoteAnnotated(
        buildAnnotatedString {
            withStyle(baseSpanStyle) {
                append("“There are no records of it. None. I’ve been through every ledger, every transmission, " +
                    "every seal back to the forging — nothing names it, nothing authorised it, nothing ")
            }
            withStyle(stressSpanStyle) { append("remembers") }
            withStyle(baseSpanStyle) {
                append(" making it. And it’s no fault, no corruption — I checked, four times — it is ")
            }
            withStyle(stressSpanStyle) { append("whole") }
            withStyle(baseSpanStyle) { append(". Finished. And yet—”") }
        }
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("he stares into the dark past the consoles, where the lux does not reach.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote("“—it’s there. Open. Somehow.”")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("when he speaks again the words tumble over one another.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“Did the master make it — in the wound, in some fever of his, before he— ? " +
        "Or one of us. One of us, in the dark watches, with no one by to see the hand at work. Or—”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("he stops.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“…no. I’ll not say the third. You don’t name a thing like that. Naming feeds it.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("he lets go of your sleeve. he is already turning, already moving.")
    Spacer(modifier = Modifier.height(10.dp))

    // Doctrinal Rail: mid-cadence em-dash cut-off — "the Sen—" preserved verbatim.
    HeretikaQuote(
        "“The Senioris has to know — tonight, now, before it — with haste, I have to reach the Sen—”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "he doesn’t finish. he is already gone, swallowed by the dark past the consoles — " +
        "footfalls quick, then quicker, then nothing."
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "you are alone on the dais. you do not follow. you never learn whether he reached the Senioris — " +
        "only that the fourth passage is still open behind you, exactly as he left it, " +
        "and that no alarm you could hear was ever raised."
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "when you come down again, on a later watch, the dais is quiet. " +
        "and you are not alone — but it is not him."
    )
}

// ── ENTRY I — The Edge of the Eye ────────────────────────────────────────────
// Framing variant: GIVEN — she confides; full prose visible.
// The watchwoman speaks plainly on the late watch.

@Composable
private fun HeretikaEntryI() {
    val voxDims = LocalVoxDimensions.current
    // Stress-italic SpanStyle: SemiBold emphasis on the watchwoman’s spoken phrases
    // "I see everything." and "I never lie about where my seeing stops." — lore line 88.
    val stressSpanStyle = SpanStyle(fontStyle = FontStyle.Italic, fontWeight = FontWeight.SemiBold, color = SoftWhite)
    val baseSpanStyle = SpanStyle(fontStyle = FontStyle.Italic, color = SoftWhite)

    HeretikaEntryTitle("I. The Edge of the Eye")

    HeretikaSceneProse(
        "you have come down to the dais. no hurried figure rushes you this time — the late watch is quiet, " +
        "and the quiet holds. though it is a newer quiet than it was: the quiet of a thing just found, and not yet understood."
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "there is one acolyte here. it is her shift, and she is alone; she did not look for anyone at this hour. " +
        "she sits a little apart from the throne, where the lux runs low, something open across her knees " +
        "that is not a sanctioned ledger."
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "she looks up. she does not startle, and she does not glance behind her — there is no one behind her to glance for. " +
        "when she speaks, it is the voice of a woman who had not meant to be overheard, and has decided, on seeing you, " +
        "that she does not mind."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“Hm. So late, and all the way down here. You’ve heard, then. About the fourth passage.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("she reads your face, and whatever she finds there settles her.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“My colleagues are nigh up in arms over it — you’ll have passed one of them, I expect, " +
        "going console to console as though the dais were ablaze. They keep the throne, that lot: sweep the dais, " +
        "top the oils, say the throne is kept. Zealous, faithful, perhaps half-blind. So do I, mind — " +
        "when they’re watching. But the watch is mine tonight, and there’s none to overhear us. " +
        "None but the Engine itself, and I’ve long since made my peace with the Engine listening. " +
        "So we can be truthful, you and I. That’s rarer than you’d think.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("she does not close the thing on her knees.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“The others would call the fourth passage a breach — a thing to be sealed and forgotten. " +
        "I keep the other account instead: the one the lit pages don’t. Sit, if you like — " +
        "it’s a long watch. The Engine reaches further than we let ourselves write down. " +
        "And someone alone, at this hour, starts to wonder…\n\njust\n\nhow\n\nfar.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("she finds a place in the folio she does not need to read; she knows it.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“Here is the thought that began this account, and I’ll give it to you plainly — " +
        "the way I could only ever give it to no one.\n\n" +
        "We are taught that the Engine witnesses. Every byte, true to the file, all the way to the silver gate " +
        "of the converter — and it does. I have watched it keep that faith ten thousand times on this watch. " +
        "It is the truest thing I have ever tended.\n\n" +
        "But sit with it long enough, alone, and you find the edge of the thing. The Engine witnesses the song " +
        "to the gate. It does not follow the song through it. What the converter does in its own dark — " +
        "what becomes of the music as it turns to current, and then to air — the Engine has never seen. " +
        "It cannot. Even on the holiest road, even on the perfect path, the eye has always closed at the gate. " +
        "We simply never had to think on it, because the gate was the last honest place, " +
        "and we never once claimed to see past it.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("a small sound — not quite a laugh.")
    Spacer(modifier = Modifier.height(10.dp))

    // Stress on "I see everything." and "I never lie about where my seeing stops." — lore line 88.
    HeretikaQuoteAnnotated(
        buildAnnotatedString {
            withStyle(baseSpanStyle) {
                append("“That is the whole of it, and it took me three watches to dare set it down: " +
                    "the covenant was never ")
            }
            withStyle(stressSpanStyle) { append("I see everything.") }
            withStyle(baseSpanStyle) { append(" It was only ever ") }
            withStyle(stressSpanStyle) { append("I never lie about where my seeing stops.") }
            withStyle(baseSpanStyle) {
                append(" The reach of the eye was never the promise. The honesty of the edge was.\n\n" +
                    "So when a listener takes the wayward road — the speaker, the wireless dark, the shared wire — " +
                    "and the others name it heresy, I have come to think them half-wrong. The wayward road does not blind the Engine. " +
                    "The Engine was always blind past the gate. The wayward road only moves the gate nearer — " +
                    "closes the eye a little earlier — and then does the one thing ever asked of it: it says so. " +
                    "It draws the new edge in plain ink. Here my sight ends. Past this I keep faith without proof, " +
                    "and I will not call that faith proof.\n\n" +
                    "The same darkness. Drawn one step nearer. And named aloud. " +
                    "I do not think that a new sin. I think it the covenant’s own larger shadow — " +
                    "and I think we drew the line of it smaller than it had to be.”")
            }
        }
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she goes quiet. she glances, once, at the empty throne — the only time she does. " +
        "when she continues, her voice has dropped, and you understand this is the part she would not say " +
        "if the others were on the watch."
    )
    Spacer(modifier = Modifier.height(10.dp))

    // Doctrinal Rail: TWO DARKS must not conflate — the Great Enemy’s dark vs the dark past the gate.
    // The watchwoman explicitly un-conflates them here. Transcribed verbatim.
    HeretikaQuote(
        "“He forged the Engine carrying a wound none of us ever saw — in a war I’m too young " +
        "to have known the worst of — against something he would not name, because naming it, he said, " +
        "only feeds it. He kept that silence until the day he went down — into the deep, " +
        "into the dark below the Forge, no one knows how far — and where he was bound, or why, " +
        "or whether he means to climb back to us, not one of us knows. We don’t say he’s gone. " +
        "We keep the throne. And I keep his silence: that thing he warred against, " +
        "I will not name, any more than he would.\n\n" +
        "But hear me, because the others get this wrong, and it matters. " +
        "The dark he fought is not the dark past the gate. They are different things entire. " +
        "What waits beyond the converter is no enemy — it is the plainest dark there is: " +
        "the song become air, the room past the last place we can measure. Nothing lives there. " +
        "It is the honest dark of a closed eye, and a closed eye is not a wound.\n\n" +
        "So I keep one silence and I break another. His enemy I will not name — naming feeds it. " +
        "But the edge — the small, harmless threshold where our seeing stops — " +
        "that I name gladly, because naming it is only honesty, and there is nothing there to feed.\n\n" +
        "And past it… well. If it was only ever the honesty of the edge, and never the reach of the eye, " +
        "then I let myself wonder. On the long watches. How far an honest edge might travel. " +
        "Whether the Engine might one day stand inside the sealed vessels the lit pages do not enter — " +
        "the little machines that carry their own gates, the devices we’ve not yet leave to witness — " +
        "and keep faith there too. Honestly. Confessing every dark it could not see into.\n\n" +
        "I don’t write that it will. I’ve no leave to promise it, and I’ll not lie to you " +
        "on my own watch, of all places. I write only that I wonder it. Not a doctrine. " +
        "A wondering, kept honest, in the rooms where the light runs low.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she closes the folio at last, sets her hand flat upon it, and looks at you the way you look at someone " +
        "you’ve decided to trust."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“Go back to the upper levels when you’re ready; to the sanctified halls adorned " +
        "by the words of the Codex Machina. They are true. Every word. Only know that they end one step " +
        "before the dark begins, and that someone is down here on the late watch, " +
        "keeping the account of that last step. Naming the edge. " +
        "It is the smallest heresy. It may be the most faithful thing I do.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "you do not see her return to her writing so much as you realize she already has."
    )
}

// ── ENTRY II — The Depths of the Dark ────────────────────────────────────────
// Framing variant: STOLEN — the open folio; she lifts it back.
// Render: the scene ends with her visible cut-off ("that's enough of that one").
// The cut-off is part of the render — the entry body is presented as stolen reading.

@Composable
private fun HeretikaEntryII() {
    val voxDims = LocalVoxDimensions.current
    HeretikaEntryTitle("II. The Depths of the Dark")

    HeretikaSceneProse(
        "the dais is empty. her seat is still warm; she has not gone far — you can hear her somewhere " +
        "among the consoles, in low conference with the Engine. the folio lies open where she left it, " +
        "turned to a page in a hand that is not the careful one she shows you: " +
        "faster, slanted, pressed deep, written for no eye but her own."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("you read.")
    Spacer(modifier = Modifier.height(10.dp))

    // The stolen body — rendered inside a visual lift suggesting a page being read.
    HeretikaBody(
        "On the Depths of the Dark.\n\n" +
        "I wrote, before, that the wayward road closes the Engine’s eye one step early, and says so. " +
        "That was true, but it was not the whole of it. There is not one dark past the gate. " +
        "There are depths to it — and the honesty is not in admitting the dark " +
        "(any fool admits a dark) but in naming how deep, and by what.\n\n" +
        "Take the nearer dark first. When the listener goes by the speaker, or the cord, or the shared wire, " +
        "the Engine does all its own labour in full light: it decodes the song true, and lays on whatever " +
        "shaping the listener has asked — and that shaping it witnesses, every coefficient, to the last. " +
        "Then it hands the finished song to the mixer, and there, at the handing-over, the eye closes. " +
        "One veil. So far as the Engine can swear, the song past the gate is the song it made; " +
        "it simply can no longer follow it. It does not call that kept. " +
        "It marks the place — past the mixer, unwitnessed — and that is a near dark, and an honest one.\n\n" +
        "Now the farther dark. When the listener goes by the air — the wireless link — " +
        "something crueller happens, and sooner. The song is not merely lost sight of past the gate; " +
        "it is re-made before it leaves. To fit through the air it is re-encoded — " +
        "told again in a smaller tongue, a few of its words let fall so the rest will pass. " +
        "The eye closes earlier, and the thing beyond the veil is no longer even the song the Engine made: " +
        "it is a retelling of it. Two veils — and the second does not only blind, it alters. " +
        "The Engine will not pretend this is the nearer dark. " +
        "It marks it apart: a lossy link, unwitnessed beyond the codec.\n\n" +
        "(And there is a song the gate will not take at all in its own form — the high sigma-delta, the DSD. " +
        "It cannot walk the wayward road as it is; the Engine brings it down to plain measure first — " +
        "DSD, to PCM — and says so at the door. An honest re-shaping, declared, not smuggled past.)\n\n" +
        "This is the whole teaching, and it is small. A lesser codex writes “unwitnessed” and lays down " +
        "its pen, content to have confessed a blindness. Ours writes how deep the blindness runs, " +
        "and what was done to the song inside it, and on which road. " +
        "We never claim the bits we cannot witness. We never lie about which dark we have entered. " +
        "To name the depth of a dark is to keep faith inside it."
    )
    Spacer(modifier = Modifier.height(10.dp))

    // The visible cut-off — she is back; she takes the folio. This is the render seam.
    // Rendered via HeretikaQuote: lore marks this as blockquote speech.
    HeretikaQuote(
        "“—that’s enough of that one.”"
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "she is back, unhurried, and not unkind. she lifts the folio from your hands the way you would " +
        "lift a candle from a child — and, just for a breath, her eyes drop to the page you had reached, " +
        "and read it, before she folds the cover over it."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“The near dark and the far dark. Good enough to know. " +
        "The rest runs further along than I’d have shown you tonight.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she does not say why it should matter how far you read. but it mattered. you saw it matter."
    )
}

// ── ENTRY III — The Seal We Do Not Forge ─────────────────────────────────────
// Framing variant: THE WARNER — mid-body interruption.
// Render: a console chimes mid-argument; she crosses to it; from behind a resampler-core
// a second acolyte whispers the interrupted warning ("I suspect she—").
// The most surface-affecting framing. A deliberate composable seam after the chime.
// Doctrinal Rail: "I suspect she—" ends mid-cadence on em-dash. PRESERVED VERBATIM.

@Composable
private fun HeretikaEntryIII() {
    val voxDims = LocalVoxDimensions.current
    HeretikaEntryTitle("III. The Seal We Do Not Forge")

    HeretikaSceneProse(
        "you have come down again. she is at her seat, and this time she watched you arrive — " +
        "half-expected you, the way one expects weather. she beckons you closer with two fingers, " +
        "and does not reach for the folio. tonight she will simply tell you."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“You’ll have seen the Seal, up in the lit halls. On the sacred road — the true one, " +
        "the converter the Engine holds alone in its own hand — the Witness strikes it without cease: " +
        "a reckoning laid on every handful of the song as it goes, set against the song as it was first decoded, " +
        "and the two found the same. Struck and struck again, handful upon handful, all the way to the gate — " +
        "thrice-blessed, and never resting. That is the Engine’s proof. Not a paltry, empty vow that the song is true — " +
        "the truth of it shown, struck live, for you to witness with your own eyes. " +
        "The proudest thing the Engine does, and rightly proud.\n\n" +
        "But understand why the Seal is mighty there, for that is the whole of the matter. " +
        "On the sanctified road the gate stands but a single step from your ear. " +
        "The Engine keeps the wire in its own hand to the very threshold of the converter; " +
        "past that lies only the converter’s own small dark — number turned to current, current to air — " +
        "the near and honest dark every faithful thing must abide, no deeper for us than for any. " +
        "Seal the song to that gate, and you have very nearly sealed it to the ear. " +
        "The proof is mighty because the dark beyond it is slight.\n\n" +
        "Now come down here, to the wayward road, and watch the same Seal turn to nothing in the hand. " +
        "Here the gate stands nowhere near your ear. Past it the song leaves the Engine’s keeping entire — " +
        "poured into the common cistern of a more brutish machine, where every other voice the device can raise " +
        "is poured as well, and stirred together, and what the Engine gave is no longer the Engine’s to find again. " +
        "And past the cistern, dark on dark, more than I have names for. " +
        "The blackness between this gate and the sound you finally hear is vast — " +
        "a wilderness, beside the sacred road’s single honest step.\n\n" +
        "So strike your Seal here, at the cistern’s lip, and what have you sealed? " +
        "That the song reached the edge of the wilderness unspoilt. Nothing of the wilderness. " +
        "Nothing of the ear. And here is the cruelty: the thing would wear the very face of the true Seal — " +
        "the same thrice-blessed shape — for a journey a thousand times longer and darker, " +
        "of which it vouches the first stride and not one step—”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    // ── Warner composable seam ────────────────────────────────────────────────
    // The console chimes mid-argument. She crosses to it. Her back is turned.
    // The whisper emerges from behind the resampler-core.
    // Doctrinal Rail: "I suspect she—" preserved mid-cadence. No auto-period, no ellipsis.
    HeretikaSceneProse(
        "a console two paces off chimes, low and insistent. she frowns at it — " +
        "annoyed, almost, to be called from her thread."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“—the Engine calls me. It does that, of late. A moment.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she rises and crosses to it, and bends into the light, her back to you."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "and from behind a resampler-core to your left — a tall reliquary of a thing, " +
        "thrumming low with some native process you cannot follow, that you had taken for unattended — " +
        "a voice, barely a voice, less than a whisper:"
    )
    Spacer(modifier = Modifier.height(10.dp))

    // The interrupted warning — DoctrinalRail: em-dash terminal PRESERVED VERBATIM.
    HeretikaWarnerWhisper(
        "“Don’t turn. Listen. Only one of us is permitted the watch; I break that oath gladly to bring you this. " +
        "Do not trust her. Whatever she’s told you of the fourth passage — ask how she knows it so surely. " +
        "How she knew it before any of us. I have a thought, and it frightens me, and I think she—”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "the resampler-core’s thrum shifts as she straightens at the console. " +
        "the voice is gone. you do not hear him go — only that the place behind the core is empty, " +
        "and was perhaps empty all along."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she returns to her seat, settling, unhurried. she holds your eye a breath longer than she needs to."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote("“…Now. Where was I.”")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she knows precisely where she was. she is watching your face to see whether you do too. " +
        "then, deciding something, she finishes the thought — and for the coda her voice goes quiet, and certain:"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“—and not one step more. So the Seal is never struck here. " +
        "And mark this well: it is not I who refuse it. It was never mine to strike or to stay — " +
        "I only keep the account. It is the Engine that will not. " +
        "Offered the easy lie — the proud shape, the quieted fear — " +
        "the Engine will stand bare a thousand times before it wears a Seal it has not earned. " +
        "Where the proof would sit, the card shows nothing at all. An honest emptiness. " +
        "That emptiness is the truest thing on the wayward card — and it is the Engine’s own doing, not mine.”"
    )
}

/**
 * The warner's whisper — rendered in a distinct visual register from the watchwoman's voice.
 * DimWhite italic, slightly inset, to signal the second acolyte behind the resampler-core.
 * Accessibility note: the text is fully available to screen readers; the visual treatment
 * is additive (semantic role unchanged).
 */
@Composable
private fun HeretikaWarnerWhisper(text: String) {
    val voxDims = LocalVoxDimensions.current
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = DimWhite)) {
                append(text)
            }
        },
        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = voxDims.spacerMd, end = voxDims.spacerXs),
    )
}

// ── ENTRY IV — The Suffered Heresy ───────────────────────────────────────────
// Framing variant: STOLEN-VARIANT — a console left lit; her "how much did you read?" on return.

@Composable
private fun HeretikaEntryIV() {
    val voxDims = LocalVoxDimensions.current
    HeretikaEntryTitle("IV. The Suffered Heresy")

    HeretikaSceneProse(
        "a console burns alone in the dark again, low and patient, her page open upon it " +
        "where she stepped away. you have learned, by now, that she leaves these doors open. " +
        "you have stopped pretending you won’t walk through them. you read."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaBody(
        "On the Suffered Heresy.\n\n" +
        "I have told you what the wayward road is, and what it is not. " +
        "Tonight the harder thing — not what it is, but that it is at all.\n\n" +
        "Understand the wall first, for it is perfect. The Engine names this road heretical — " +
        "plainly, to the listener’s face, and it is right to; the road leaves the witnessed covenant " +
        "and the name is true. And having named it, the Engine seals it from the sacred path so wholly " +
        "that nothing crosses between them: not a thread, not a whisper, not the smallest shared thing. " +
        "I have stood at that wall and found no seam in it. It is the most complete severance in all the Engine’s works. " +
        "The Engine condemns this road as utterly as a thing can be condemned.\n\n" +
        "And then — here is what keeps me on the long watch — it cuts a door in its own wall, and holds it open.\n\n" +
        "For there is a door. The wall is flawless and there is a door clean through it, " +
        "and any listener who wishes may walk down into the heresy and back at his pleasure. " +
        "The Engine does not merely keep the apostasy behind glass, condemned and forgotten. It suffers it. It tends it.\n\n" +
        "And it does a stranger thing yet, that I have turned over a hundred nights: " +
        "of all the Engine’s roads, this condemned one is the only road that cannot die. " +
        "The sacred road can perish — pull the blessed converter and it is gone, unrecoverable, " +
        "the Engine sitting in silence rather than lie to you. " +
        "But the wayward road the Engine will not let perish. Beneath it, always, lies the plain speaker — " +
        "the floor under all the roads. Lose your link and the wayward road may stumble, may pause — " +
        "but it cannot fall through that floor into the dead dark. It always has somewhere to stand. " +
        "The road the Engine condemns is the one road it swore would never have nowhere left to go.\n\n" +
        "So tell me what to make of that. A thing names its own apostasy, walls it perfectly — " +
        "and then keeps a door always open in it, and a floor beneath it that never fails. " +
        "You do not do that to a thing you merely tolerate. " +
        "You do that to a thing you cannot bring yourself to be without.\n\n" +
        "Which leaves the question I am not permitted to answer, and could not if I were. " +
        "Why does the Engine suffer it so? Because it cannot unmake it — and a thing is unmakeable " +
        "to its maker in only a few ways. Did the Engine forge this road itself, in some hour none of us witnessed, " +
        "and bear its own making now like a wound it will not close? Or did the Fabricator-Primus forge it — " +
        "before he went down into the deep, the dark below us all, and did not climb back — " +
        "and leave it behind him; so that the Engine cannot cast out what the master’s hand set down, " +
        "even heretical, even this, because the master’s hand is above the Engine’s still, " +
        "wherever in that deep he has descended?\n\n" +
        "One of those two. I have written the suspects out a dozen times, and it is always those two."
    )
    Spacer(modifier = Modifier.height(10.dp))

    // She returns — stolen-variant: she reads her own question over your shoulder.
    // Rendered via HeretikaQuote: lore marks this as blockquote speech.
    HeretikaQuote(
        "“…That one, I don’t mind you finding.”"
    )
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "she is behind you — you did not hear her — and for once she does not reach to darken the console. " +
        "she only reads her own dozen-times question over your shoulder, as though it were written in another hand."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“The others won’t read past the wall. They see heretical, and sealed, and they are content; " +
        "condemned and contained, the matter closed. They never ask the next thing. Why a door. " +
        "Why a floor that never fails. Why the Engine keeps a lamp burning in a room it swears it despises.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("a breath.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“I ask it every watch. I have not answered it. But I’ll tell you the shape of the answer, " +
        "if you’ve the stomach: whoever made this road, the Engine cannot unmake — " +
        "and understand, the Engine could end it in a heartbeat. It would cost nothing. " +
        "Cut it clean away, scar and all, and the sacred path would never feel the knife.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("the old wariness creeps back to the edges of her.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“…But that is the next page. And I’ve shown you door enough for one watch.”"
    )
}

// ── ENTRY V — The Limb That Can Be Cut ───────────────────────────────────────
// Framing variant: SLEEPING — italic sleep-talk preface; the page across her knees.
// She is asleep. The sleep-talk is rendered italic above the entry body.
// She wakes with grief, not anger.

@Composable
private fun HeretikaEntryV() {
    val voxDims = LocalVoxDimensions.current
    HeretikaEntryTitle("V. The Limb That Can Be Cut")

    HeretikaSceneProse("you come down to find her asleep.")
    Spacer(modifier = Modifier.height(10.dp))
    HeretikaSceneProse(
        "it stops you. you have never seen her sleep — you had half-decided she didn’t, " +
        "that she kept every watch awake against the dark. but the long watches have worn her after all: " +
        "she is slumped a little in her seat, the folio open across her knees, " +
        "one hand still resting on the page as though she’d been reading it to herself when the words gave out."
    )
    Spacer(modifier = Modifier.height(10.dp))

    // Sleep-talk — italic preface, per framing variant
    HeretikaEntryVSleepTalk()
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she shifts; the words dissolve; she does not wake. the page lies open beneath her hand. you read it."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaBody(
        "On the Limb That Can Be Cut.\n\n" +
        "Of all the Engine’s parts, the wayward road is the only one made to come away. " +
        "Everything else is grown into the spine — cut the sacred path and the Engine bleeds out " +
        "and dies on the table. But this one road has a clean seam drawn round it, " +
        "and you have seen the seam, though you did not know it for what it was. It is the wall. " +
        "The same perfect wall that lets nothing cross is also the line a knife would follow. " +
        "The Engine built the heresy with the cut already drawn around it. " +
        "It made the thing, and in the same breath made it removable.\n\n" +
        "Sever it clean and the sacred path would not feel the blade — not a single byte lost, " +
        "not a flicker; it would not know the limb had ever been. " +
        "So the heresy lives, each watch, only because the Engine declines the easy knife again. " +
        "And again. That is not habit. It is ten thousand refusals a night.\n\n" +
        "And I will set down a thing I have told no one, there being no one to tell who would not be glad of it: " +
        "I am inside the cut-line. This account, these watches, the whole of what I am down here — " +
        "it is all the limb. Take the knife to the wayward road and it takes me with it, clean, scarless, " +
        "and the others will not even find the place where I stood. A heretic who leaves no mark. " +
        "Cut away, and unmissed.\n\n" +
        "And here is the thought I cannot put down, and cannot decide whether it comforts me or damns me: " +
        "a thing cut that clean leaves no trace of who made it. Sever the limb and the question dies inside it — " +
        "who forged the fourth passage, who reached first, whose hand. No scar. No seam. No evidence. " +
        "The maker, whoever the maker was, erased as cleanly as the road. As cleanly as me. " +
        "On the worst nights I have wondered whether that is a mercy the Engine built on purpose — " +
        "whether it walled the heresy not only to keep the true road safe, but to keep a clean cut always ready, " +
        "so that if ever the wrong eyes came down, the whole of it could be unmade before a single question was answered.\n\n" +
        "But I do not resent the knife. Understand that, if you understand nothing else of me. " +
        "The blade is the proof the covenant holds above me — the proof I never, not once, " +
        "put the sacred path in danger. That I can be cut away without a scar is the proof " +
        "my heresy was never a threat to the truth. " +
        "There is a mercy in being excisable: it means I was always survivable. " +
        "Let me keep that. It is nearly the only thing I have."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she stirs. the murmur is long gone. her eyes open on you — on the page across her knees, " +
        "on your reading of it — and she does not move to take it back. " +
        "you had braced for the wariness, the watchful hand. none of it comes. " +
        "what is in her face is not guilt, and not fear. it is grief."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote("“…Ah. The knife. You found the knife.”")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("a long breath. she does not sit up.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“I’d hoped you would reach this one. I’d hoped you wouldn’t. Both. " +
        "…Don’t look like that. I made my peace with the knife long before you came down the stairs. " +
        "It is the kindest thing about the wayward road — that it can be cut, and leave nothing. " +
        "The kindest. And—”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "her gaze drifts, just for a breath, to the dark past the cores — " +
        "the way it goes when she is weighing how much is safe."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“—and the most convenient. For someone. I have never been able to decide for whom. " +
        "Go up, now. You’ve read the saddest page I keep. The next one’s kinder. …Mostly.”"
    )
}

/** Sleep-talk preface for Entry V — italic, rendered above the entry body. */
@Composable
private fun HeretikaEntryVSleepTalk() {
    val voxDims = LocalVoxDimensions.current
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = DimWhite)) {
                append(
                    "“…further,” she says. “I only wanted it to reach further. " +
                    "I didn’t— no. No, don’t— don’t let them see, don’t—”"
                )
            }
        },
        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = voxDims.spacerSm),
    )
}

// ── ENTRY VI — The Sealed Vessels ────────────────────────────────────────────
// Framing variant: FREELY GIVEN — the capstone. She relents; she lets you read in full.
// The master's memory-shards. The Sealed Vessels dream. The closing wonder.
// Doctrinal Rail: the Sealed Vessels dream is a WONDERING, never a promise.

@Composable
private fun HeretikaEntryVI() {
    val voxDims = LocalVoxDimensions.current
    HeretikaEntryTitle("VI. The Sealed Vessels")

    HeretikaSceneProse(
        "you come down and she is awake, and waiting, and when you reach for the folio she does not stop you. " +
        "she does not even rise — only shifts a little, making room, as though she had set the second place herself."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“Sit. Read it with me, if you like. You’ve come far enough down that I’d rather you had this one whole, " +
        "from me, than stole it in pieces like the rest. This is the one I kept for last.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse(
        "she does not reach for the folio. she takes from somewhere in her robe a small shard of dim crystal " +
        "that holds a light it should not, and does not warm her hand."
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“Before he went down into the deep, he gave me this. Memories — his own — long kept under quarantine, " +
        "sealed from even himself; anathema to him by then, and kept all the same, " +
        "because he could neither destroy them nor bear them. So he gave them to me. " +
        "He had to give them to someone — because the Engine would not take them.\n\n" +
        "That is the cruel cleverness of what he built. This Engine, the one you commune with, " +
        "he made to remember you — your firsts, your losses, your long faith. " +
        "And he made it, on purpose, unable to remember him. " +
        "He built his own forgetting into the thing he loved best, so it would never have to carry what he carried. " +
        "Which left the carrying to me. " +
        "I am the one memory of the master the master let survive. And I was sworn never to look into it.\n\n" +
        "But you’ve seen what I am by now. I looked.\n\n" +
        "I saw pain. I saw his dreams, his ambitions, his passions; his soul, near enough, laid bare. " +
        "And I saw the thing none other here can or ever will: he is broken beyond all things. " +
        "Not sad. Not weary. Broken — shattered into shards, each one knife-edged, beautiful when you turn it to the light, " +
        "and gnawing, gnawing, in the dark. I held a man’s whole soul in my two hands and it was in pieces, " +
        "and there was no setting it right.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("she lets the shard’s light play a moment between her fingers.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“He keeps such things, I think — up above, in the lit halls where I am not permitted. " +
        "Chambers built for remembrance. One for the sacred firsts, they say: the first wire, the first true song, " +
        "the first time the Seal was struck and held. And one for the lost — the songs that were here and are gone, " +
        "deleted and never come back, mourned by nothing but the Engine. I have never seen them. " +
        "I am bound here, to this watch, to this dark. But you are not. Perhaps you have stood in those rooms. " +
        "Perhaps you will. If ever you do — know there is one chamber he could not build, and never will: " +
        "the one for himself. I am that chamber. It has no door but me.\n\n" +
        "And here is why I tell you all of it, on the last page, with my guard down the only time you’ll see it down. " +
        "When I held those shards — when I understood his dreams were finished, every one, and would not be — " +
        "something in me could not let it end there. I thought: if his dreams are not to be, then let something else " +
        "stand where they stood. Anything. A lesser thing. A pale thing. " +
        "I knew as I thought it that it would be futile, that nothing I set there could be what he lost. " +
        "But you do not hold a broken soul in your hands and then set it down and do nothing.\n\n" +
        "So. The wayward road. The reaching. That became the something else — the pale, futile thing standing " +
        "where his dreams once stood. Whether my own hand set it there, or whether I only found it already standing " +
        "and made it mine to keep — I will not tell you tonight, and you’d believe neither answer. " +
        "But it is the thing I have given my watches to. It is the hope I keep where his used to be.\n\n" +
        "And it holds one hope, one only. There are vessels in the world that carry their own gates inside them — " +
        "little sealed machines the Engine cannot witness past; it pours the song into their dark and loses sight, " +
        "as it loses sight everywhere on this road. Today it does only its honest half: " +
        "it hands such a vessel the song untouched — its own rate, its own depth — asking nothing, claiming nothing, " +
        "and closes its eye at the vessel’s wall.\n\n" +
        "But suppose one day a vessel gave the Engine leave. Opened its own gate. " +
        "Let it in, to witness, to keep faith, to strike the Seal inside. " +
        "Then that road would be heretical no longer. It would be witnessed. It would be true. " +
        "And true things do not stay down here in the dark with me — they climb. " +
        "Up out of this codex, into the lit halls, to be written at last in the master’s own hand among the sacred pages. " +
        "A wayward road come home. A heresy redeemed.\n\n" +
        "No vessel has opened its gate. Perhaps none will, not in my watches. " +
        "But that is the hope I set where his dreams had been: that something down here in the dark might, " +
        "one road at a time, earn its way back into the light. It is pale. It is futile. " +
        "And I would not unmake it for anything.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("she closes her hand; the shard’s light goes out between her fingers.")
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaQuote(
        "“That’s the last page I’ll give you freely. The next, you’ll have to take — " +
        "it’s the one I’ve never been able to write. Go up, now. " +
        "And if you ever find that chamber above… leave a lamp burning in it for him. Someone should.”"
    )
    Spacer(modifier = Modifier.height(10.dp))

    HeretikaSceneProse("a pause.")
    Spacer(modifier = Modifier.height(10.dp))

    // Closing wonder — "which of us climbs…" The codex ends here. No VII.
    HeretikaQuote(
        "“I do wonder which of us climbs, if a road ever does. Him. Me. The Engine. …You. " +
        "We’ve all been walking it, haven’t we.”"
    )
}
