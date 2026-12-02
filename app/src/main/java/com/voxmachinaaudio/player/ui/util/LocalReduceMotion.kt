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

import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Composition local carrying the reduce-motion policy for the current session.
 *
 * **Signal:** any-zero across all three `Settings.Global` animation-scale keys:
 * - `WINDOW_ANIMATION_SCALE`
 * - `TRANSITION_ANIMATION_SCALE`
 * - `ANIMATOR_DURATION_SCALE`
 *
 * Reading any-zero (rather than a single key) captures both:
 * - The OS-level "Remove animations" accessibility toggle (the primary
 *   vestibular-disorder accommodation signal), which collapses all three keys
 *   to 0 simultaneously on API ≤32 and continues to drive all three on API 33+.
 * - The developer-options "Animator duration scale" toggle, which is the
 *   secondary signal.
 *
 * **Minimum SDK:** 29 — `Settings.Global.getFloat` is available from API 17;
 * the keys named above exist since API 16. No version guard needed.
 *
 * **Usage:** provide once at the composition root (alongside `LocalVoxDimensions`)
 * via [provideReduceMotion]; consume in motion-sensitive surfaces via
 * `val reduceMotion = LocalReduceMotion.current`.
 *
 * **Registry citation:** `registry.H4-rm`.
 */
val LocalReduceMotion = compositionLocalOf { false }

/**
 * Reads the three `Settings.Global` animation-scale keys and returns `true`
 * if **any** of them is `0f` (reduce-motion policy active).
 *
 * Pure read — no side-effects. Wrapped in [remember] against [context] so the
 * value is re-derived if the context changes, but does not recompose on every
 * frame (animation scale changes require a session restart to take effect on
 * most devices).
 */
@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val resolver = context.contentResolver
        val windowScale = Settings.Global.getFloat(
            resolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1f
        )
        val transitionScale = Settings.Global.getFloat(
            resolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f
        )
        val animatorScale = Settings.Global.getFloat(
            resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        )
        windowScale == 0f || transitionScale == 0f || animatorScale == 0f
    }
}
