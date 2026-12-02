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

package com.voxmachinaaudio.player.ui.augury.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Containment row for the Rediscovery Augury shelf on the Playlists tab.
 *
 * A single bordered Column sibling to [com.voxmachinaaudio.player.ui.screens.PlaylistListScreen.BitPerfectCard]
 * — mirrors that card's structural posture exactly (background alpha, border alpha posture,
 * corner radius, padding, leading-row + spacer rhythm, conditional pulse-dot affordance,
 * content-alpha gating) but rebinds the palette register from `BadgeBitPerfect` (fidelity)
 * to `WarmWhiteAccent` (editorial). Two anointed sibling surfaces, two distinct accent
 * registers. Tap anywhere on the row toggles expansion; expanded state reveals the 8
 * augury cards inside the same bordered Column (border-grow containment).
 *
 * **Pulse-dot lifecycle invariant:** both the `rememberInfiniteTransition`
 * call AND the `Box` render live INSIDE the `if (cards.isNotEmpty() && !expanded)` block.
 * Hoisting the transition outside the guard would produce a perpetually-running coroutine
 * for the composable's lifetime, not the pulse state's lifetime.
 *
 * **Pulse exit behavior:** snap, not fade. Compose slot-table cleanup on conditional-
 * block removal is the doctrinally correct exit. Do NOT wrap the conditional in
 * `AnimatedVisibility(exit = fadeOut)` as a polish move — the simultaneous expand animation
 * absorbs the disappearance.
 *
 * **Animation synchrony:** both `tween(durationMillis = 280)` calls (AnimatedVisibility
 * specs + chevron rotation) rely on Compose's default `FastOutSlowInEasing`. Per-call easing
 * substitution breaks perceptual synchrony between the expand animation and the chevron rotation.
 *
 * **Chevron decorative invariant:** the chevron is NOT its own touch target; the whole
 * Column is `Modifier.clickable { onExpandToggle() }`. No 48dp constraint applies.
 *
 * **Structural Pattern A composition gate:**
 * [expanded] is `Boolean?` not `Boolean`. While null (prefs not yet resolved on cold launch),
 * the leading row + subtitle render (constant shell) but the `AnimatedVisibility` block
 * is NOT yet composed. Once non-null, `AnimatedVisibility` composes with the resolved
 * `visible` value; Compose's default initial-state behavior skips the enter transition,
 * so an expanded value materializes its body without a 280ms flash-open animation. The
 * chevron rotation and pulse predicate both treat null as "collapsed-looking" — chevron
 * at 0°, no pulse animation — to avoid presumption while prefs resolve.
 *
 * @param cards The materialized augury cards for the current day (may be empty on zero-card days).
 * @param expanded Persisted expanded state from
 *   [com.voxmachinaaudio.player.ui.augury.AuguryShelfViewModel.disclosureExpanded].
 *   Nullable: null = prefs not yet resolved → AnimatedVisibility composition gate held closed.
 * @param onExpandToggle Toggles persistence via VM `toggleDisclosure()`.
 * @param onCardTap Forwarded to child [AuguryCard] composables.
 * @param onCardPlay Forwarded to child [AuguryCard] composables.
 * @param onCardShuffle Forwarded to child [AuguryCard] composables.
 * @param enabled False suspends the disclosure toggle (the row's tap) while the Playlists tab's
 *   export selection mode is on: `enabled = false` on the
 *   clickable, never a swallowing `onClick = {}`, and no alpha recede. Default true leaves every
 *   other caller unchanged.
 * @param cardsEnabled False suspends the child cards' tap, Play and Shuffle likewise; forwarded as
 *   each [AuguryCard]'s `enabled`.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
public fun AuguryDisclosureCard(
    cards: List<AuguryCardRenderState>,
    expanded: Boolean?,
    onExpandToggle: () -> Unit,
    onCardTap: (AuguryCardRenderState) -> Unit,
    onCardPlay: (AuguryCardRenderState) -> Unit,
    onCardShuffle: (AuguryCardRenderState) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    cardsEnabled: Boolean = true,
    marqueeActive: Boolean = true,
) {
    val hasCards = cards.isNotEmpty()
    val voxDims = LocalVoxDimensions.current
    // Null state treated as collapsed-looking (chevron at 0°) to avoid presumption while
    // prefs resolve.
    val expandedOrFalse = expanded ?: false
    val rotationDeg by animateFloatAsState(
        targetValue = if (expandedOrFalse) 180f else 0f,
        animationSpec = tween(durationMillis = 280),
        label = "auguryChevronRotation",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MatteBlack.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            // Border palette is DimWhite.copy(alpha = 0.10f), exactly matching ManualPlaylistCard
            // at PlaylistListScreen.kt:1077 so the disclosure row integrates softly with the
            // user-authored playlists below (WarmWhiteAccent read "too white" on-device). The
            // border has no populated-vs-empty alpha conditional — the container's
            // `.alpha(if (hasCards) 1f else 0.7f)` content-alpha gating below still communicates
            // the empty-state degradation.
            // Interior accent register (WarmWhiteAccent on glyph + title + pulse-dot) is
            // the editorial-distinction signal; only the OUTLINE uses
            // the playlist-card neutral palette.
            .border(
                width = 1.dp,
                color = DimWhite.copy(alpha = 0.10f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(enabled = enabled) { onExpandToggle() }
            .padding(16.dp)
            .alpha(if (hasCards) 1f else 0.7f),
    ) {
        // ---- Leading row: glyph + title + (conditional pulse) + chevron ----
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("◈", color = WarmWhiteAccent, fontSize = 18.sp)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                RediscoveryAuguryCopy.Ceremonial.AUGURIES_DISCLOSURE_TITLE,
                style = MaterialTheme.typography.labelLarge,
                color = WarmWhiteAccent,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.SemiBold,
            )
            // Pulse-dot guard: BOTH the rememberInfiniteTransition and the Box live
            // INSIDE this conditional block. Hoisting either
            // ships a perpetually-running coroutine in the empty/expanded state.
            // Strict `expanded == false` (NOT `!expandedOrFalse`): the pulse must NOT
            // animate while prefs are unresolved (null) — wait until DataStore emits.
            if (hasCards && expanded == false) {
                Spacer(modifier = Modifier.width(8.dp))
                val pulse = rememberInfiniteTransition(label = "auguryPulse")
                val pulseAlpha by pulse.animateFloat(
                    initialValue = 0.3f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(800, easing = LinearEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "auguryAlpha",
                )
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .alpha(pulseAlpha)
                        .background(WarmWhiteAccent, CircleShape),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = DimWhite,
                modifier = Modifier.rotate(rotationDeg),
            )
        }

        // Marquee: the disclosure subtitle truncated on-device, so it uses basicMarquee mirroring the
        // AuguryCard subtitle pattern at AuguryCard.kt:121-127 (iterations = Int.MAX_VALUE).
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            RediscoveryAuguryCopy.Ceremonial.AUGURIES_DISCLOSURE_SUBTITLE,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            modifier = Modifier.basicMarquee(iterations = if (marqueeActive) Int.MAX_VALUE else 0),
        )

        // Structural Pattern A composition gate: AnimatedVisibility is
        // ONLY composed when `expanded` is non-null. While DataStore has not yet emitted,
        // the block is absent from the slot table — no flash-open, no flash-collapse. On
        // first non-null composition, AnimatedVisibility's default initial-state behavior
        // skips its enter transition, so a `true` value materializes its body without
        // the 280ms expand+fadeIn animation. Subsequent toggles run the animations normally.
        Spacer(modifier = Modifier.height(8.dp))
        if (expanded != null) {
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(animationSpec = tween(durationMillis = 280)) +
                    fadeIn(animationSpec = tween(durationMillis = 280)),
                exit = shrinkVertically(animationSpec = tween(durationMillis = 280)) +
                    fadeOut(animationSpec = tween(durationMillis = 280)),
            ) {
                // Non-lazy Column inside the disclosure's `item {}` slot — nested
                // LazyColumns are forbidden in Compose. The 8-card payload is bounded
                // and acceptable as a non-lazy Column.
                //
                // Inter-card breathing rhythm uses `voxDims.spacerSm`. This is
                // a novel breathing register (BP has no expanded children), distinct from
                // the leading-row / glyph-gap / pre-AnimatedVisibility spacers that
                // mirror BitPerfectCard verbatim under the sub-bucket sentinel contract.
                Column(verticalArrangement = Arrangement.spacedBy(voxDims.spacerSm)) {
                    cards.forEach { card ->
                        AuguryCard(
                            cardState = card,
                            onTap = { onCardTap(card) },
                            onPlay = { onCardPlay(card) },
                            onShuffle = { onCardShuffle(card) },
                            enabled = cardsEnabled,
                            marqueeActive = marqueeActive,
                        )
                    }
                }
            }
        }
    }
}
