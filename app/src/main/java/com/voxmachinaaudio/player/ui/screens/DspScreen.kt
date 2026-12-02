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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.BASSPRINT_MARK_ICON_SIZE
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_LABEL
import kotlinx.coroutines.flow.collectLatest

/** The BassPrint pill's index (the second pill, between EQ and Crossfeed). */
const val DSP_TAB_BENEDICTION = 1

/**
 * The width of the gutter on each side of the pill strip, holding a scroll chevron. `LocalVoxDimensions.horizontalPadding`
 * is 20 dp on Compact but deliberately NOT used: it grows on Regular and Large and would shrink the strip's viewport. A
 * named constant instead (about 20 dp).
 */
private val STRIP_GUTTER_WIDTH = 20.dp

/**
 * One side gutter of the pill strip: a fixed-width box that draws a muted decorative chevron only while [visible]. No
 * click, no touch target, no description; the width is kept whether or not the arrow shows.
 */
@Composable
private fun StripGutter(icon: androidx.compose.ui.graphics.vector.ImageVector, visible: Boolean) {
    Box(modifier = Modifier.width(STRIP_GUTTER_WIDTH), contentAlignment = Alignment.Center) {
        if (visible) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = DimWhite,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/**
 * DSP screen — hosts Equalizer, BassPrint (the Basshead's Benediction), Crossfeed, Resampler, and Convolver
 * sub-sections via pill selector, in that order (indices 0..4). The selected index lives in the host
 * beside `shellOverlay` (`MainActivity`), so it survives the overlay's disposal and is sticky: DSP
 * reopens on the pill last shown, and Back from the Loudness Measurement link returns to BassPrint.
 * It is `rememberSaveable` there, never on disk.
 */
@Composable
fun DspScreen(
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    eqContent: @Composable () -> Unit,
    benedictionContent: @Composable () -> Unit,
    crossfeedContent: @Composable () -> Unit,
    resamplerContent: @Composable () -> Unit,
    convolverContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pagerState = rememberPagerState(initialPage = selectedTab) { 5 }

    // Sync pager → pill
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collectLatest { page ->
            onTabSelected(page)
        }
    }

    // Sync pill → pager.
    //
    // With three pills, end-to-end taps
    // (e.g. EQ → Convolver) animated through the middle page and the user
    // could interrupt the animation, leaving the pager visually stuck
    // between two tabs. animateScrollToPage doesn't snap, and chaining
    // multi-page animations through a discrete pill tap is the wrong
    // semantic anyway. scrollToPage is an instant snap — same UX the EQ /
    // Resampler 2-pill version had for adjacent jumps, applied uniformly.
    LaunchedEffect(selectedTab) {
        if (pagerState.currentPage != selectedTab) {
            pagerState.scrollToPage(selectedTab)
        }
    }

    val voxDims = LocalVoxDimensions.current

    Column(modifier = modifier.fillMaxSize()) {
        // Title — VoxScreenHeader per registry.H1
        // No onBack — DSP is accessed via bottom nav tab, not a back-stack push.
        // Marquee at Tier 2 on Compact at scale ≥1.5 is accepted.
        VoxScreenHeader(title = "DIGITAL SIGNAL PROCESSING")

        // Title→nav gap is spacerXs (6dp Compact) to reclaim vertical
        // above the pill stack, part of the EQ/DSP compaction.
        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // Pill selector — five natural-width tabs in a scrolling strip.
        // Labels show whole; the strip scrolls, and a fixed gutter on each side holds a decorative chevron
        // that shows only while the strip can scroll that way. voxDims.spacerXs for the outer padding and the spacing.
        val tabs = listOf("Equalizer", BENEDICTION_LABEL, "Crossfeed", "Resampler", "Convolver")
        val stripState = rememberLazyListState()
        // The selected chip comes WHOLLY into view whenever the page changes (a tap, a pager swipe or the BassPrint return
        // path). A chip already wholly visible is left where it is; otherwise it is scrolled to the strip's start, which
        // puts all of it in view (no chip is wider than the strip). On the first composition the list has not been laid out,
        // so it always animates to the selected chip (harmless).
        LaunchedEffect(selectedTab) {
            val info = stripState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == selectedTab }
            val wholly = item != null &&
                item.offset >= info.viewportStartOffset &&
                item.offset + item.size <= info.viewportEndOffset
            if (!wholly) stripState.animateScrollToItem(selectedTab)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = voxDims.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Derived from the list state on every frame; nothing is latched. The gutter keeps its width whether or not
            // the chevron shows, so the strip never shifts.
            StripGutter(
                icon = Icons.Filled.ChevronLeft,
                visible = stripState.canScrollBackward,
            )
            LazyRow(
                state = stripState,
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(tabs) { index, label ->
                    val isActive = selectedTab == index
                    FilterChip(
                        selected = isActive,
                        onClick = { onTabSelected(index) },
                        label = {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                        // The BassPrint pill carries the BassPrint mark (cog ring with three bars) beside its name.
                        leadingIcon = if (index == DSP_TAB_BENEDICTION) {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_bassprint_mark),
                                    contentDescription = null,
                                    modifier = Modifier.size(BASSPRINT_MARK_ICON_SIZE),
                                )
                            }
                        } else null,
                    )
                }
            }
            StripGutter(
                icon = Icons.Filled.ChevronRight,
                visible = stripState.canScrollForward,
            )
        }

        // Nav→content gap is spacerXs (6dp Compact), part of the
        // EQ/DSP compaction.
        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // Content pager
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
        ) { page ->
            when (page) {
                0 -> eqContent()
                1 -> benedictionContent()
                2 -> crossfeedContent()
                3 -> resamplerContent()
                4 -> convolverContent()
            }
        }
    }
}
