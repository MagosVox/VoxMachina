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

package com.voxmachinaaudio.player.ui.theme

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * The Text Contrast tier-color carrier.
 *
 * Names the three always-dim read-text tiers ([secondary]/[tertiary]/
 * [quaternary]) the ladder lifts — the `α 0.60`/`0.50`/`0.40` clusters that
 * fail AA at Standard — plus [lead], the opaque-`DimWhite` title/label drawn
 * beside those tiers. [lead] holds at opaque `DimWhite` at indices 0–2 and
 * lifts at indices 3–4, so a title stays at or above its paired secondary text
 * at every stop instead of being overtaken by it. Per-tier live call-site counts drift
 * as the app grows — see `Doctrine/ui_canonical_registry.md registry.C8` for
 * the current figures rather than a count hand-copied here. Each field is
 * a semi-transparent [Color] — `DimWhite.copy(alpha = …)` at the lower stops,
 * `SoftWhite.copy(alpha = …)` at the upper two — never a
 * pre-composited opaque hex, so it composites correctly over every real host.
 *
 * [com.voxmachinaaudio.player.persistence.PlaybackStateStore.setTextContrastLevel]
 * commits the ordinal, and Settings → Display → "Text Contrast" is the
 * user-facing subpage that drives it (`TextContrastScreen`/`TextContrastRoute`,
 * `MainActivity.kt`). At level 0 every field remains byte-identical to the
 * literal it replaces.
 */
data class VoxTextContrastColors(
    val secondary: Color,
    val tertiary: Color,
    val quaternary: Color,
    val lead: Color,
) {
    companion object {
        /**
         * Index 0 — Standard (level 0, the first stop in the UI). Each field here MUST equal
         * the literal it replaces at every converted call site
         * (`DimWhite.copy(alpha = …)` for the three tiers, opaque `DimWhite`
         * for [lead]), so conversion is byte-identical at Standard.
         * Do not hand-tune these values independently of
         * [SECONDARY_LADDER]/[TERTIARY_LADDER]/[QUATERNARY_LADDER]/[LEAD_LADDER]
         * index 0 — they are the same authored constants.
         */
        val Standard = VoxTextContrastColors(
            secondary = DimWhite.copy(alpha = SECONDARY_LADDER[0]),
            tertiary = DimWhite.copy(alpha = TERTIARY_LADDER[0]),
            quaternary = DimWhite.copy(alpha = QUATERNARY_LADDER[0]),
            lead = DimWhite.copy(alpha = LEAD_LADDER[0]),
        )
    }
}

// Hue held: both bases are neutral greys. Indices below are 0-based (index 0 =
// Standard). SoftWhite is the base at indices 3–4 because DimWhite cannot reach
// Maximum even at α 1.00. Alpha alone is not monotonic across stops (the base
// changes at index 3); composited brightness is, rising about 21 grey levels per
// stop over CharcoalGray, and every tier stays below primary text (SoftWhite).
//
// LEAD_LADDER holds opaque DimWhite (192 composited over CharcoalGray) at
// indices 0–2, then lifts to about 212 and 230 on SoftWhite, so lead stays at or
// above secondary at every stop and below opaque SoftWhite.

private val STOP_BASE = arrayOf(DimWhite, DimWhite, DimWhite, SoftWhite, SoftWhite)
private val SECONDARY_LADDER = floatArrayOf(0.60f, 0.73f, 0.87f, 0.75f, 0.85f)
private val TERTIARY_LADDER = floatArrayOf(0.50f, 0.64f, 0.77f, 0.68f, 0.78f)
private val QUATERNARY_LADDER = floatArrayOf(0.40f, 0.53f, 0.67f, 0.60f, 0.70f)
private val LEAD_LADDER = floatArrayOf(1.00f, 1.00f, 1.00f, 0.84f, 0.93f)

/**
 * Resolves the per-tier [VoxTextContrastColors] for an ordinal stop.
 *
 * Pure lookup into the authored ladder (a per-stop neutral-grey base and
 * per-tier α) — no runtime colour-math beyond `.copy(alpha = …)`.
 * [level] clamps into `0..4`; any
 * out-of-range ordinal (a corrupt persisted value, a future ladder
 * shrink) silently falls back to the nearest valid stop rather than
 * throwing, matching the fail-quiet posture of every other persisted
 * ordinal in [com.voxmachinaaudio.player.persistence.PlaybackStateStore].
 */
fun textContrastColorsFor(level: Int): VoxTextContrastColors {
    val stop = level.coerceIn(0, SECONDARY_LADDER.lastIndex)
    return VoxTextContrastColors(
        secondary = STOP_BASE[stop].copy(alpha = SECONDARY_LADDER[stop]),
        tertiary = STOP_BASE[stop].copy(alpha = TERTIARY_LADDER[stop]),
        quaternary = STOP_BASE[stop].copy(alpha = QUATERNARY_LADDER[stop]),
        lead = STOP_BASE[stop].copy(alpha = LEAD_LADDER[stop]),
    )
}

/**
 * Composition local carrying the current Text Contrast tier colors.
 *
 * **Dynamic** `compositionLocalOf` (NOT `staticCompositionLocalOf`) — mirrors
 * [com.voxmachinaaudio.player.ui.util.LocalReduceMotion] and
 * [com.voxmachinaaudio.player.ui.util.LocalVoxDimensions]: the value
 * legitimately changes at runtime (the level changes on Slider commit)
 * and every consuming composable must recompose when it does.
 *
 * Provided once at the composition root (`MainActivity.kt`, alongside
 * `LocalVoxDimensions`), sourced from the persisted ordinal
 * ([com.voxmachinaaudio.player.persistence.PlaybackStateStore.textContrastLevel])
 * via `collectAsStateWithLifecycle`. The writer
 * ([com.voxmachinaaudio.player.persistence.PlaybackStateStore.setTextContrastLevel])
 * sits behind Settings → Display → "Text Contrast"; at the default level 0 this
 * resolves to [VoxTextContrastColors.Standard] ⇒ byte-identical to the
 * literals it replaced.
 */
val LocalTextContrastColors = compositionLocalOf { VoxTextContrastColors.Standard }
