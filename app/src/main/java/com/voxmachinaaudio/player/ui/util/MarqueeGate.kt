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

package com.voxmachinaaudio.player.ui.util

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * Settle window (ms) that per-row title marquees stay suspended AFTER a list stops scrolling,
 * before re-arming. Sized to outlast the platform stretch-overscroll recede. This is a
 * probabilistic bound calibrated to the supported device range, NOT a hard guarantee: on
 * severely constrained legacy hardware a maximal-velocity fling can push the recede toward
 * ~550ms, so the window is set above that measured worst case with margin. Raising it further
 * is safe and imperceptible — basicMarquee has its own ~1.2s start delay, which masks the
 * settle window entirely. See [rememberDebouncedMarqueeActive] for why this debounce is
 * load-bearing.
 */
private const val MARQUEE_SETTLE_DELAY_MS = 750L

/**
 * Marquee-active gate: suspends per-row title marquees while [listState] is scrolling AND for a
 * [MARQUEE_SETTLE_DELAY_MS] settle window after it stops, then re-arms.
 *
 * The post-settle debounce is load-bearing, not cosmetic. Re-enabling marquee on the exact frame
 * `isScrollInProgress` flips false swaps `Modifier.basicMarquee` into every visible row at once — a
 * synchronized relayout of the whole viewport landing precisely as the stretch-overscroll recede
 * begins. That burst preempts the recede and freezes the stretch, displacing the drawn rows from
 * their hit-test rects (the overscroll-freeze / tap-decouple defect). Holding marquee off until the
 * recede completes removes the collision. Imperceptible in practice: basicMarquee has its own ~1.2s
 * start delay, so the extra settle window before arming is invisible.
 *
 * Canonical for every catalog/track list whose rows carry a `SongItem` title marquee — the Library
 * Tracks + Folders lists AND the sibling detail screens (Artist / Album / Playlist / Augury). See
 * `registry.T2b` in `Doctrine/ui_canonical_registry.md`; the raw `!isScrollInProgress` gate is
 * INSUFFICIENT and must not be reintroduced.
 *
 * `collectLatest` provides the debounce: a scroll restart during the delay cancels the pending
 * re-arm and drops marquee straight back off.
 */
@Composable
internal fun rememberDebouncedMarqueeActive(listState: LazyListState): Boolean {
    var active by remember(listState) { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collectLatest { scrolling ->
            if (scrolling) {
                active = false
            } else {
                delay(MARQUEE_SETTLE_DELAY_MS)
                active = true
            }
        }
    }
    return active
}
