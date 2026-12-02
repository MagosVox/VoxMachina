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

package com.voxmachinaaudio.player

import android.content.Context
import android.content.res.Configuration

/**
 * The font-scale pin (Geometric Canon, `registry.L8`): "Font size stays the way it
 * is." One definition of the override, two consumers:
 *
 * - [MainActivity.attachBaseContext] applies [overrideConfiguration] to the Activity, so
 *   every window the Activity opens (root, Compose `Dialog`, Compose `Popup`) derives its
 *   density from a context whose `fontScale` is 1.0.
 * - [pinned] wraps a context that is NOT the Activity's — the application context, which
 *   the Activity's override never touches — for the two sites that must outlive the
 *   Activity (`PlaybackViewModel`'s regrant-denied toast, `CodexScreen`'s frontispiece
 *   summons). On API 29 a text toast inflates in-process from the context it is given, so
 *   the wrapped context holds the pin there; from API 30 the framework hands text toasts to
 *   the system to draw (`getView()` returns null, gravity and margins are no-ops — Android 11
 *   behavior changes, "Text toast API changes") and no context the Engine passes reaches
 *   that text. That wall, and the SystemUI-drawn media notification, are the pin's stated
 *   boundary.
 *
 * Only `fontScale` is set: an otherwise-unset [Configuration] inherits every other field
 * from its base and keeps following the base's changes. Pinned by
 * `EngineFontScalePinComposeTest` (instrumented) and `FontScalePinSourceTest` (JVM).
 */
object FontScalePin {
    const val PINNED_FONT_SCALE = 1f

    /** A sparse override: `fontScale` set, every other field unset (inherited). */
    fun overrideConfiguration(): Configuration = Configuration().apply { fontScale = PINNED_FONT_SCALE }

    /** [context] re-based on a configuration whose `fontScale` is pinned; the base itself is untouched. */
    fun pinned(context: Context): Context = context.createConfigurationContext(overrideConfiguration())
}
