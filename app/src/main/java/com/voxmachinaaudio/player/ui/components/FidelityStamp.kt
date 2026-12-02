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

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.data.AlbumFidelity
import com.voxmachinaaudio.player.data.FidelityChevron
import com.voxmachinaaudio.player.data.FidelityTier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.ui.screens.annex.annexFormatDepthBits
import com.voxmachinaaudio.player.ui.screens.annex.annexFormatRateHz
import com.voxmachinaaudio.player.ui.theme.BadgeBitPerfect
import com.voxmachinaaudio.player.ui.theme.BadgeDspActive
import com.voxmachinaaudio.player.ui.theme.BadgeLosslessProcessing
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.util.formatLabel

/**
 * Formats a [FidelityValue] into its dignified display string. **UI-side formatting**
 * (`data/` carries structured fidelity only; all string
 * rendering lives here). Pure, so it is unit-testable off the Compose runtime.
 *
 * Reuse anchors:
 * - [FidelityValue.Lossless] → `"‹depth-bits› · ‹rate-kHz›"` via `annexFormatDepthBits`
 *   / `annexFormatRateHz` (`ui/screens/annex/AnnexDsdRateLogic.kt`) — matches Now
 *   Playing / Annex rendering, e.g. `24-bit · 96 kHz`.
 * - [FidelityValue.Dsd] → `DsdRate.fromBitRateHz(rateHz).displayName`
 *   (`audio/dsd/DsdRate.kt`), e.g. `DSD64`. Falls back to the generic `"DSD"` label
 *   when the rate doesn't resolve to a known multiple (defensive — should not occur
 *   for witnessed tracks, but never renders an empty stamp).
 * - [FidelityValue.Lossy] → `UiFormatters.formatLabel(mimeType)`, e.g. `AAC`, `MP3`.
 *   Note: a null-mime lossy track classifies as `Lossy("")`; `formatLabel`
 *   on an empty string falls through to its `else` branch and yields a blank result
 *   (`"".substringAfter('/').uppercase()` → `""`). Guarded here: blank/empty results
 *   degrade to the generic `"Lossy"` label rather than an empty stamp.
 */
internal fun formatFidelityValue(value: FidelityValue): String = when (value) {
    is FidelityValue.Lossless ->
        "${annexFormatDepthBits(value.bitDepth)} · ${annexFormatRateHz(value.sampleRateHz)}"
    is FidelityValue.Dsd ->
        DsdRate.fromBitRateHz(value.rateHz.toLong())?.displayName ?: "DSD"
    is FidelityValue.Lossy -> {
        val label = formatLabel(value.mimeType)
        label.ifBlank { "Lossy" }
    }
}

/** Tier → fidelity-state color token. `registry.C1` amendment (browse-surface overload). */
internal fun colorForTier(tier: FidelityTier) = when (tier) {
    FidelityTier.LOSSY -> BadgeDspActive
    FidelityTier.STANDARD_LOSSLESS -> BadgeLosslessProcessing
    FidelityTier.HIRES_OR_DSD -> BadgeBitPerfect
}

/**
 * Compact stamp font size. Explicit override
 * below `labelSmall` (11sp); see [FidelityStamp] KDoc §Visual identity for the exception
 * rationale.
 */
internal val FIDELITY_STAMP_FONT_SIZE = 8.sp

/** Compact letter-spacing companion to [FIDELITY_STAMP_FONT_SIZE] — tightened tracking. */
internal val FIDELITY_STAMP_LETTER_SPACING = (-0.2).sp

/** Chevron enum → glyph. Muted metadata tone, never tier-colored. */
internal fun glyphForChevron(chevron: FidelityChevron): String = when (chevron) {
    FidelityChevron.NONE -> ""
    FidelityChevron.UP -> "▴"
    FidelityChevron.DOWN -> "▾"
    FidelityChevron.BOTH -> "▴▾"
}

/** Screen-reader-legible fragment describing a [FidelityChevron]'s deviation direction. */
private fun chevronContentDescriptionFragment(chevron: FidelityChevron): String = when (chevron) {
    FidelityChevron.NONE -> ""
    FidelityChevron.UP -> ", some higher-fidelity tracks"
    FidelityChevron.DOWN -> ", some lower-fidelity tracks"
    FidelityChevron.BOTH -> ", tracks both above and below this fidelity"
}

/**
 * Builds the screen-reader [Modifier.semantics] `contentDescription` for a [FidelityStamp]
 * from its already-formatted [stampText] and [chevron]. Pure, extracted off the Compose
 * runtime so it is directly unit-testable.
 *
 * Replaces the full `" · "` delimiter (not the bare `'·'` glyph) — a bare-glyph replace
 * leaves the flanking spaces in place and turns `"24-bit · 96 kHz"` into a triple-spaced
 * `"24-bit   96 kHz"` for screen readers.
 */
internal fun accessibleFidelityLabel(stampText: String, chevron: FidelityChevron): String =
    buildString {
        append(stampText.replace(" · ", " "))
        append(chevronContentDescriptionFragment(chevron))
    }

/**
 * Shelf fidelity stamp — a compact, dignified chip rendering an album's aggregated
 * source-fidelity ([AlbumFidelity]) on browse surfaces. `null` renders nothing.
 *
 * ## Visual identity
 * - **Stamp text:** medium-weight, monospace, colored by [FidelityTier] via [colorForTier] — the
 *   row's single colored element. Monospace is deliberate: an instrument-cluster readout
 *   register, distinct from prose (precision industrial), not a
 *   stylistic flourish.
 * - **Size:** the shelf stamp reads too
 *   large/messy at `labelSmall` (11sp). Explicit compact override:
 *   [FIDELITY_STAMP_FONT_SIZE] (8.sp) + [FIDELITY_STAMP_LETTER_SPACING] ((-0.2).sp),
 *   layered on `labelSmall` via `.copy()` (retains the Outfit family/line-height base;
 *   overrides only size + tracking). An explicit `sp` fontSize is normally forbidden
 *   (Geometric Canon — inherit typography scale), but this is a named
 *   exception, not a silent invention. Applies
 *   uniformly to every [FidelityStamp] use (shelf + per-track) — both read compact
 *   by design.
 * - **Chevron glyph:** muted metadata tone (`SoftWhite.copy(alpha = 0.5f)` — the same
 *   `faintColor` derivation as `ObscuraAlbumRow` (`CantorObscuraPanel.kt`) and the shared
 *   `AlbumTrackRow` (`components/AlbumTrackRow.kt`)). **Chevron weight is
 *   `FontWeight.Medium`, shared with the stamp** (not regular): the chevron is a small
 *   glyph at the same compact size, and a regular-weight glyph next to a medium stamp
 *   read as visually thin/mismatched in review; medium-shared keeps the whole trailing
 *   slot reading as one instrument-cluster unit. Distinguishing signal is color (muted
 *   vs. tier), not weight.
 *
 * ## Layout
 * - Trailing intrinsic-width slot: sized via [Modifier.wrapContentWidth],
 *   never a hardcoded `dp` — a fixed-width slot clips at fontScale 1.5–2.0 on
 *   Compact-Short. Callers place this as the last child of a `Row` alongside a
 *   `weight(1f)` name/metadata `Column`; this composable does not itself constrain
 *   the row width.
 *
 * ## Accessibility
 * The whole stamp+chevron unit carries a single [Modifier.semantics] content
 * description in words (e.g. "24-bit 96 kHz, some lower-fidelity tracks") so a
 * screen reader is not handed a bare glyph pair.
 *
 * @param fidelity Aggregated album fidelity, or `null` (all-unwitnessed) — renders nothing.
 * @param modifier Applied to the outermost element.
 */
@Composable
fun FidelityStamp(
    fidelity: AlbumFidelity?,
    modifier: Modifier = Modifier,
) {
    if (fidelity == null) return

    val stampText = formatFidelityValue(fidelity.value)
    val stampColor = colorForTier(fidelity.tier)
    val chevronGlyph = glyphForChevron(fidelity.chevron)
    val faintColor = SoftWhite.copy(alpha = 0.5f)

    val accessibleLabel = accessibleFidelityLabel(stampText, fidelity.chevron)

    // Compact override: layer size + tracking onto labelSmall via
    // .copy() so the Outfit family/line-height base is retained; only size + tracking shrink.
    val compactStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = FIDELITY_STAMP_FONT_SIZE,
        letterSpacing = FIDELITY_STAMP_LETTER_SPACING,
    )

    Row(
        modifier = modifier
            .wrapContentWidth()
            .semantics { contentDescription = accessibleLabel }
            .testTag("fidelity_stamp"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stampText,
            style = compactStyle,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace,
            color = stampColor,
        )
        if (chevronGlyph.isNotEmpty()) {
            // sub-token glyph gutter — intentional, below voxDims.spacerXs floor
            Spacer(modifier = Modifier.width(2.dp))
            Text(
                text = chevronGlyph,
                style = compactStyle,
                // Medium-shared weight with the stamp (punch-list #3) — see KDoc rationale.
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace,
                color = faintColor,
            )
        }
    }
}
