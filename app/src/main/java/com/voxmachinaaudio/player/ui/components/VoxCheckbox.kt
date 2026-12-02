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

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion

/**
 * Canonical checkbox component for Vox Machina — `registry.K1`.
 *
 * Built on Material3's [Checkbox] with explicit [CheckboxDefaults.colors] overrides for every
 * supported color field in this Material3 version: checked/unchecked container fills,
 * checkmark, and all three disabled states. (This project's Material3 version does not expose
 * separate `*BorderColor` fields — the border IS the unchecked/checked color.) All six
 * supported fields are explicitly set; no field routes to a Material3 ambient theme token.
 *
 * Reuses Material3 Checkbox rather than
 * reinventing via Canvas, preserving existing animation, accessibility, and focus semantics.
 *
 * Key invariants (registry.K1):
 * - **Tick color:** `WarmWhiteAccent` (primary-affordance text token per `registry.C1`).
 *   `Auramite` is explicitly forbidden — ornament category, cross-category violation.
 * - **Glyph size:** `LocalVoxDimensions.current.checkboxGlyphSize` (20/24/28dp C/R/L,
 *   added to `VoxDimensions`, `registry.K1`).
 * - **Touch target:** 48dp minimum via [minimumInteractiveComponentSize]. Applied to the
 *   outermost modifier so the interactive area exceeds the visual glyph on smaller buckets.
 * - **Pressed state:** scale pulse `1f → 1.08f → 1f` over 80ms.
 * - **Focus ring:** 1.5dp border at `WarmWhiteAccent.copy(alpha=0.5f)` when focused.
 * - **Disabled state:** `DimWhite.copy(alpha=0.3f)`, non-interactive — tap is a no-op.
 * - **Reduce-motion:** animation collapses to instant snap (0ms) via `rememberReduceMotion()`
 *   at `LocalReduceMotion.kt:62`. NOT a raw `Settings.Global.getFloat(...)` inline read.
 * - **RTL:** no hardcoded `Alignment.Start` or `LayoutDirection` overrides; natural reflow.
 *
 * @param checked          Current checked state.
 * @param onCheckedChange  Called when the user toggles the checkbox. Pass `null` for disabled.
 * @param enabled          When false, renders disabled appearance and ignores taps.
 * @param modifier         Applied to the outermost interactive surface.
 */
@Composable
fun VoxCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val reduceMotion = rememberReduceMotion()

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    // Pressed scale pulse: 1f -> 1.08f on press, returns to 1f on release.
    // Geometric, not color-bloom — MatteBlack background mutes the default ripple.
    val scaleAnimDuration = if (reduceMotion) 0 else 80
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 1.08f else 1f,
        animationSpec = tween(durationMillis = scaleAnimDuration, easing = FastOutSlowInEasing),
        label = "voxCheckboxScale",
    )

    // Focus ring modifier — visible highlight for d-pad / accessibility traversal.
    // Vox's dark palette swallows default system focus indicators; explicit override required.
    val focusRingModifier = if (isFocused && enabled) {
        Modifier.border(
            width = 1.5.dp,
            color = WarmWhiteAccent.copy(alpha = 0.5f),
            shape = RoundedCornerShape(4.dp),
        )
    } else {
        Modifier
    }

    Checkbox(
        checked = checked,
        onCheckedChange = if (enabled) onCheckedChange else null,
        enabled = enabled,
        interactionSource = interactionSource,
        colors = CheckboxDefaults.colors(
            // Checked container fill — subtle tinted background when checked
            checkedColor = WarmWhiteAccent.copy(alpha = 0.15f),
            // Tick glyph — primary-affordance token per registry.C1. Auramite forbidden.
            checkmarkColor = WarmWhiteAccent,
            // Unchecked border — DimWhite family, subdued but legible on MatteBlack
            uncheckedColor = DimWhite.copy(alpha = 0.6f),
            // Disabled states — DimWhite.copy(alpha=0.3f) per registry.K1 specification.
            // All three disabled variants declared explicitly to prevent Material3 defaults
            // routing to theme `primary` (which is WarmWhiteAccent in Vox, but cross-category).
            disabledCheckedColor = DimWhite.copy(alpha = 0.3f),
            disabledUncheckedColor = DimWhite.copy(alpha = 0.3f),
            disabledIndeterminateColor = DimWhite.copy(alpha = 0.3f),
            // NOTE on border colors: Material3 in this project does NOT expose checkedBorderColor /
            // uncheckedBorderColor / disabledBorderColor as separate CheckboxDefaults.colors(...) parameters.
            // The border IS the uncheckedColor / checkedColor / disabledCheckedColor lines above.
            // All 6 CheckboxColors fields supported by this Material3 version are explicitly set;
            // none routes to a Material3 ambient theme token.
        ),
        modifier = modifier
            // 48dp touch target floor — Geometric Canon §II.5 and registry.K1.
            // Applied before requiredSize so the interactive area wraps the visual glyph.
            .minimumInteractiveComponentSize()
            // Glyph size per VoxScreenClass bucket — registry.K1 + registry.S1.
            // requiredSize overrides Material3's intrinsic glyph size to match the bucket value.
            .requiredSize(voxDims.checkboxGlyphSize)
            .then(focusRingModifier)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
    )
}

/**
 * Tri-state sibling of [VoxCheckbox], built on Material3's [TriStateCheckbox], the
 * indeterminate-capable counterpart to [Checkbox] that [VoxCheckbox] itself
 * wraps — same reuse-Material3-not-Canvas posture, extended to the one
 * additional [ToggleableState.Indeterminate] visual Material3 already
 * defines. Colors are the EXACT same [CheckboxDefaults.colors] fields
 * [VoxCheckbox] sets (including [CheckboxDefaults.colors]'s
 * `checkedColor`/`checkmarkColor` doing double duty for the indeterminate
 * dash, per Material3's own `TriStateCheckbox` contract) — no second color
 * scheme introduced. No pressed-scale-pulse/focus-ring duplication here;
 * this variant is reserved for the folder-scope picker's per-row use, which
 * does not currently need those (kept minimal; the
 * two composables can be reconciled into one if a second tri-state call site
 * ever emerges).
 *
 * @param state    Current [ToggleableState] — [ToggleableState.On] (checked),
 *                  [ToggleableState.Off] (unchecked), or
 *                  [ToggleableState.Indeterminate] (mixed subtree).
 * @param onClick  Called on tap. Material3's [TriStateCheckbox] does not
 *                  compute the next state for you (unlike [Checkbox]'s
 *                  boolean toggle) — the caller decides what a tap on an
 *                  indeterminate row means (this picker's convention:
 *                  indeterminate → fully checked, checked → fully
 *                  unchecked). Pass `null` for disabled (the opaque
 *                  "Other Sources" row).
 */
@Composable
fun VoxTriStateCheckbox(
    state: ToggleableState,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val enabled = onClick != null

    TriStateCheckbox(
        state = state,
        onClick = onClick,
        enabled = enabled,
        colors = CheckboxDefaults.colors(
            checkedColor = WarmWhiteAccent.copy(alpha = 0.15f),
            checkmarkColor = WarmWhiteAccent,
            uncheckedColor = DimWhite.copy(alpha = 0.6f),
            disabledCheckedColor = DimWhite.copy(alpha = 0.3f),
            disabledUncheckedColor = DimWhite.copy(alpha = 0.3f),
            disabledIndeterminateColor = DimWhite.copy(alpha = 0.3f),
        ),
        modifier = modifier
            .minimumInteractiveComponentSize()
            .requiredSize(voxDims.checkboxGlyphSize),
    )
}
