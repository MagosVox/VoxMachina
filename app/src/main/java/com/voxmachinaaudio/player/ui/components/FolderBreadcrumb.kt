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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Tail-anchored breadcrumb navigation strip for the folder browser.
 *
 * Shows the navigation path from root to current folder. Root entry is always
 * present and labeled [rootLabel] (default "Storage" for local storage).
 * Preceding segments are tappable (dimmed). The rightmost segment is the
 * current folder (full brightness, not tappable).
 *
 * Overflow strategy: when the full path does not fit the available width,
 * leading segments are dropped and replaced by a tappable "…" (jumps to root).
 * The leaf segment ellipsizes if it alone exceeds the remaining width — this
 * is the navigation-useful case: near-ancestors stay tappable, distant ones
 * collapse behind the ellipsis.
 *
 * Touch targets: every tappable inline `Text` node carries
 * `Modifier.minimumInteractiveComponentSize()` to honor the Geometric-Canon
 * 48dp floor independent of glyph size.
 *
 * [rootLabel] lets a network-browse
 * caller surface its own root (server/share name) through the SAME
 * canonical component rather than forking a parallel breadcrumb; the two
 * existing LOCAL storage call sites ([com.voxmachinaaudio.player.ui.screens.LibraryScreen],
 * [com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen])
 * pass nothing and inherit the "Storage" default.
 */
@Composable
public fun FolderBreadcrumb(
    /** Ordered list of folder names from root to current (not including the root label). */
    pathSegments: List<String>,
    onRootTap: () -> Unit,
    onSegmentTap: (index: Int) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Label for the root crumb. Defaults to "Storage" for local storage callers;
     * a caller with a non-storage root (e.g. a network server or share name)
     * passes its own label here.
     */
    rootLabel: String = "Storage",
) {
    val voxDims = LocalVoxDimensions.current
    val atRoot = pathSegments.isEmpty()
    val textStyle = MaterialTheme.typography.bodySmall
    val measurer = rememberTextMeasurer()
    // The 48dp floor of `minimumInteractiveComponentSize()`, in px: every tappable element lays out at least this wide.
    val minTargetPx = with(LocalDensity.current) { 48.dp.roundToPx() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                PaddingValues(
                    horizontal = voxDims.horizontalPadding,
                    vertical = voxDims.spacerSm,
                ),
            ),
    ) {
        val maxWidthPx = constraints.maxWidth
        val visibleStartIndex = remember(pathSegments, maxWidthPx, textStyle, rootLabel, minTargetPx) {
            computeVisibleStartIndex(pathSegments, maxWidthPx, rootLabel, minTargetPx = minTargetPx) { s ->
                measurer.measure(s, textStyle).size.width
            }
        }
        val hasElision = visibleStartIndex > 0

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Leading element: "Storage" when the full path fits; otherwise "…"
            // takes Storage's place entirely (still tappable, still jumps to root).
            // This is tail-only elision — the visible segments are the deepest
            // ones, which are the navigation-useful tap targets.
            if (hasElision) {
                Text(
                    text = "…",
                    style = textStyle,
                    color = WarmWhiteAccent,
                    modifier = Modifier
                        .clickable(onClick = onRootTap)
                        .minimumInteractiveComponentSize(),
                    maxLines = 1,
                )
            } else {
                Text(
                    text = rootLabel,
                    style = textStyle,
                    color = if (atRoot) SoftWhite else WarmWhiteAccent,
                    modifier = if (atRoot) {
                        Modifier
                    } else {
                        Modifier
                            .clickable(onClick = onRootTap)
                            .minimumInteractiveComponentSize()
                    },
                    maxLines = 1,
                )
            }

            for (index in visibleStartIndex..pathSegments.lastIndex) {
                val segment = pathSegments[index]
                val isLast = index == pathSegments.lastIndex
                Separator()
                val baseColor = if (isLast) SoftWhite else DimWhite
                val segModifier = when {
                    isLast -> Modifier.weight(1f, fill = false)
                    else -> Modifier
                        .clickable { onSegmentTap(index) }
                        .minimumInteractiveComponentSize()
                }
                Text(
                    text = segment,
                    style = textStyle,
                    color = baseColor,
                    modifier = segModifier,
                    maxLines = 1,
                    overflow = if (isLast) TextOverflow.Ellipsis else TextOverflow.Clip,
                )
            }
        }
    }
}

@Composable
private fun RowScope.Separator() {
    Text(
        text = " / ",
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.tertiary,
        maxLines = 1,
    )
}

/**
 * Tail-only elision. Greedy: try to show the full path with the leading-label anchor
 * ([rootLabel] — "Storage" for local callers, an arbitrary server-generic label such
 * as "Browse" for network ones); if it overflows, replace that leading label + all
 * dropped interior segments with a single leading "…" and keep dropping segments from
 * the front until the whole row fits, or only the leaf remains. If even the leaf
 * overflows, return its index — `TextOverflow.Ellipsis` on the leaf handles the
 * remainder.
 *
 * The leading element width is `rootWidth` (measured from the caller-supplied
 * [rootLabel], NOT a hardcoded literal) when nothing is dropped (start == 0), or
 * `ellipsisWidth` when anything is dropped (start > 0) — the "…" *replaces* the
 * leading label rather than chaining behind it. This preserves the deepest,
 * navigation-useful segments and surrenders the distant root to the tappable "…".
 *
 * Extracted from the composable as pure logic (taking a width-measurement lambda) so
 * the algorithm is JVM-unit-testable without a Compose runtime. The composable
 * supplies a measurer-backed lambda and its own live [rootLabel]; tests supply a
 * deterministic char-count proxy and an explicit label.
 *
 * The budget measures the caller-supplied [rootLabel] actually shown (a network caller's
 * server/share label is wider than "Storage" in the general case), never a hardcoded "Storage".
 *
 * The budget honours the 48dp touch-target floor. Every
 * TAPPABLE element (the leading root label or "…", and every non-leaf segment) lays out
 * under `minimumInteractiveComponentSize()`, so it is as wide as the larger of its text and
 * the floor; the budget counts it at `max(measured, minTargetPx)`. The leaf is not tappable
 * and counts at its text width. Budgeting text alone let the padded short segments overrun
 * the strip and squeeze the leaf to "..". [minTargetPx] is the floor in px, passed from the
 * composable (48.dp through the live density), so this function stays pure; the default `0`
 * is the unpadded budget.
 */
internal fun computeVisibleStartIndex(
    segments: List<String>,
    maxWidthPx: Int,
    rootLabel: String,
    minTargetPx: Int = 0,
    measureWidth: (String) -> Int,
): Int {
    if (segments.isEmpty() || maxWidthPx <= 0) return 0
    val rootWidth = maxOf(measureWidth(rootLabel), minTargetPx)
    val sepWidth = measureWidth(" / ")
    val ellipsisWidth = maxOf(measureWidth("…"), minTargetPx)
    val segWidths = IntArray(segments.size) { i ->
        val text = measureWidth(segments[i])
        if (i == segments.lastIndex) text else maxOf(text, minTargetPx)
    }

    for (start in 0..segments.lastIndex) {
        val leadingWidth = if (start == 0) rootWidth else ellipsisWidth
        var w = leadingWidth
        for (i in start..segments.lastIndex) {
            w += sepWidth + segWidths[i]
        }
        if (w <= maxWidthPx) return start
    }
    return segments.lastIndex
}
