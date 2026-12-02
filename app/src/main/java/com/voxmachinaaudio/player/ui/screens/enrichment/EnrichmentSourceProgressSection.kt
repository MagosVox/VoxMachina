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

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus
import com.voxmachinaaudio.player.ui.components.COGITATING_SIGIL_INLINE_SLOT_SIZE
import com.voxmachinaaudio.player.ui.components.CogitatingSigil
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Per-source enrichment progress indicator. **ONE shared composable, called from BOTH [AcoustIdSettingsScreen]
 * and [DiscogsSettingsScreen]** (no per-screen duplicate copy),
 * same package as [RestartIdentificationFooter] and mirroring its own
 * "internal, shared-by-both-spokes" visibility.
 *
 * **A dumb renderer.** Every number/label already lives on
 * [status] ([EnrichmentProgressStatus]): no DB read, no
 * rate-limiter/[com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]
 * call, no business logic here. [status] `null` (that source's acquisition
 * is not running) renders
 * NOTHING, mirroring how [LoudnessManagementScreen]'s own
 * `LibraryCoverageProgress` hides its status slot when there is nothing live
 * to show.
 *
 * **Structure (two SIBLING bars, not one):**
 * 1. A bounded "X of Y" [LinearProgressIndicator], the SAME sibling-bar
 *    shape [LoudnessManagementScreen]'s own `LibraryCoverageProgress`
 *    establishes (`LoudnessManagementScreen.kt:411`), driven LIVE off
 *    [status]'s own `x`/`y`, never [CogitatingSigil]'s own
 *    `progress` param (that is a DIFFERENT, smaller 96dp inline bar meant for
 *    a determinate sub-task fill, not this section's own headline metric).
 * 2. [CogitatingSigil] called with `progress = null`, shown ONLY while
 *    [EnrichmentProgressStatus.Identifying] (real in-flight work; the cog
 *    spinning is the liveness proof), never during
 *    [EnrichmentProgressStatus.RateLimited]/[EnrichmentProgressStatus.PacingThrottled]/
 *    [EnrichmentProgressStatus.Paused]/[EnrichmentProgressStatus.Offline]/
 *    [EnrichmentProgressStatus.MissingPrerequisite] (LV-1: no fetch
 *    is actually in flight during any of those; a spinning cog there
 *    would itself be the "presentation-indistinguishable from healthy
 *    progress" lie) or
 *    [EnrichmentProgressStatus.AllProcessed] (the cog stops). Its own
 *    built-in dots ticker is passed a fixed short stem word ("Identifying"),
 *    NEVER [status]'s own variable-length [EnrichmentProgressStatus.listenerLabel]
 *    (`CogitatingDots.label` is short-word-only; routing a long,
 *    countdown-bearing label through it would truncate/jank).
 * 3. A SEPARATE `Text` for [EnrichmentProgressStatus.listenerLabel] itself,
 *    the full, possibly countdown-bearing status sentence, always shown for
 *    every non-null [status]. Single-line (`maxLines = 1`, ellipsis) for
 *    every state EXCEPT [EnrichmentProgressStatus.MissingPrerequisite] (LV-1),
 *    which WRAPS (`maxLines =
 *    4`, mirroring the reassurance caption's own treatment below), because
 *    that state's label is its ONLY actionable guidance (the reassurance caption
 *    is suppressed for it, item 4 below), so a single-line truncation would
 *    silently drop the load-bearing "turn it on to identify" clause at
 *    Compact width × large font-scale.
 * 4. The reassurance caption, shown ONLY on the three states adjacent to
 *    the "Restart Identification" footer where a paced countdown could be
 *    misread as a hang ([EnrichmentProgressStatus.RateLimited]/
 *    [EnrichmentProgressStatus.PacingThrottled]/[EnrichmentProgressStatus.Paused]).
 *    Never shown on [EnrichmentProgressStatus.Identifying] (nothing to
 *    reassure against: it is visibly working),
 *    [EnrichmentProgressStatus.Offline] (a genuine connectivity absence, not
 *    a "should I restart?" moment), [EnrichmentProgressStatus.NothingToIdentify],
 *    [EnrichmentProgressStatus.AllProcessed] (both already-resolved
 *    states with no live pacing to explain), or
 *    [EnrichmentProgressStatus.MissingPrerequisite] (LV-1: the
 *    shared "resolves on its own" copy would be FALSE there; see [status]'s
 *    own case-4 code comment below). This caption WRAPS (a generous
 *    `maxLines`, not a single-line cap): it names Restart's real purpose
 *    (tag/folder changes elsewhere), and at Compact width × large font-scale
 *    a single-line cap would truncate the sentence BEFORE that clause, inverting
 *    the message into the false "restart never helps". The [Column] already lives inside a scrolling
 *    parent, so the caption's extra lines simply push content down rather
 *    than clip.
 *
 * **The `animateContentSize()` height-jump guard**, carried verbatim from
 * [LoudnessManagementScreen]'s own `LibraryCoverageProgress` precedent
 * (`LoudnessManagementScreen.kt:442`): this section's own height changes
 * materially across states (bar-only vs. bar+cog+dots vs. +reassurance
 * caption), so the whole [Column] animates its own size rather than snapping.
 *
 * **The bar drives
 * DIRECTLY off [EnrichmentProgressStatus.x]/[EnrichmentProgressStatus.y],
 * carried on every non-hidden variant.** A per-composition
 * `remember { mutableIntStateOf(0) }` pair, updated only
 * from [EnrichmentProgressStatus.Identifying]/[EnrichmentProgressStatus.AllProcessed],
 * would leave every OTHER state (RateLimited/PacingThrottled/Paused/Offline)
 * without counts, so a listener who opened the screen mid-429
 * (300-of-500 already identified) would see a FRESH composition's held pair still
 * at its `0`/`0` initial value under "Paced by the server — resuming in
 * 4 min": a false EMPTY bar next to a truthful-sounding label, precisely the
 * false-progress presentation to avoid (never a false 100%, and just as
 * much never a false 0% while real progress exists). The coverage
 * witness reads `x`/`y` unconditionally on every tick, BEFORE the
 * halt/online/suspension checks ever run (`EnrichmentProgressStatus.fromInputs`'s
 * own precedence table), so every variant carries the live reading through its own constructor.
 * This composable is
 * a pure re-derivation from [status] on every recomposition, no local
 * `remember` state at all.
 *
 * **INV-F (Discogs shrinking-bar carry).** There is no monotonic guard against
 * a smaller reading superseding a larger one: a Discogs row re-admitted by
 * the `[U6]` mechanism after a tag edit legitimately moves [status]
 * from [EnrichmentProgressStatus.AllProcessed] back to
 * [EnrichmentProgressStatus.Identifying] with a smaller `x`; this bar simply
 * renders that fresh, honest reading, never a fabricated floor, never a
 * latched maximum. Staying a dumb renderer (no second stateful "have I ever
 * seen 100%" signal, no held state of any kind) is deliberate.
 */
@Composable
internal fun EnrichmentSourceProgressSection(
    status: EnrichmentProgressStatus?,
    modifier: Modifier = Modifier,
) {
    if (status != null) {
        val voxDims = LocalVoxDimensions.current

        Column(
            modifier = modifier
                .fillMaxWidth()
                .animateContentSize(),
        ) {
            // (1) The bounded X-of-Y bar, driven LIVE off status.x/status.y
            // (class KDoc above), never a held/reset local pair.
            // Skipped for EnrichmentProgressStatus.NothingToIdentify: y == 0
            // there by definition, so no bar reading is meaningful.
            if (status !is EnrichmentProgressStatus.NothingToIdentify) {
                val fraction = if (status.y > 0) {
                    (status.x.toFloat() / status.y.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = WarmWhiteAccent,
                    trackColor = DimWhite.copy(alpha = 0.15f),
                )
                Spacer(modifier = Modifier.height(voxDims.spacerXs))
            }

            // (2) The cog — spinning ONLY while genuinely in flight.
            if (status is EnrichmentProgressStatus.Identifying) {
                CogitatingSigil(
                    label = "Identifying",
                    size = COGITATING_SIGIL_INLINE_SLOT_SIZE,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(voxDims.spacerXs))
            }

            // (3) The full status sentence, separate from the cog's own
            // short dots ticker.
            // EnrichmentProgressStatus.MissingPrerequisite WRAPS (mirrors
            // the reassurance caption's own maxLines=4 treatment) rather
            // than the single-line ellipsis every other state uses: that
            // state's label is the ONLY actionable guidance it carries (the
            // reassurance caption below is deliberately suppressed for it;
            // see the (4) block's own comment), so truncating it at
            // Compact-width x large font-scale would silently drop the
            // load-bearing "turn it on to identify" clause.
            val statusLabelMaxLines = if (status is EnrichmentProgressStatus.MissingPrerequisite) 4 else 1
            Text(
                status.listenerLabel,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                maxLines = statusLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )

            // (4) Reassurance: only on the states adjacent to the
            // Restart footer's own mis-tap risk.
            // It deliberately EXCLUDES [EnrichmentProgressStatus.MissingPrerequisite]
            // here: the shared "resolves on its own — restart only after tag
            // or folder changes" copy would be FALSE for that state (it does
            // NOT resolve on its own; the missing toggle needs to be turned
            // on); that state's own [EnrichmentProgressStatus.listenerLabel]
            // already carries its own actionable guidance instead.
            if (status is EnrichmentProgressStatus.RateLimited ||
                status is EnrichmentProgressStatus.PacingThrottled ||
                status is EnrichmentProgressStatus.Paused
            ) {
                Spacer(modifier = Modifier.height(voxDims.spacerXs))
                // The caption WRAPS rather than truncating:
                // at Compact width × font-scale 2.0 a
                // single-line cap truncates BEFORE the load-bearing "restart
                // only after tag or folder changes" clause, inverting the
                // requirement into the false "restart never helps" framing.
                // A generous line cap preserves the full sentence at every
                // screen-class × font-scale combination this canon supports;
                // the section already lives inside a `verticalScroll`, so the
                // extra vertical lines cost nothing.
                Text(
                    EnrichmentReviewCopy.ENRICHMENT_PROGRESS_REASSURANCE,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
